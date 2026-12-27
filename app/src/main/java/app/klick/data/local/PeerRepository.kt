package app.klick.data.local

import android.content.Context
import android.util.Base64
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.KeystoreManager
import app.klick.crypto.MlDsa44
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Stores paired friends and their X25519/Ed25519 identities + shared secrets
 * inside the Tink + Jetpack DataStore encrypted vault (backed by Android Keystore),
 * with a sealed sidecar copy on disk so a vault read failure never empties the friends list.
 */
class PeerRepository(
    private val keystore: KeystoreManager,
    context: Context
) {
    private val filesDir: File = context.applicationContext.filesDir

    private val _peers = MutableStateFlow<List<PairedPeer>>(emptyList())
    val peers: StateFlow<List<PairedPeer>> = _peers.asStateFlow()

    @Volatile
    private var dbMirror: VoiceDropDatabase? = null

    init {
        _peers.value = loadFromSecurePrefs()
    }

    fun attachDatabaseMirror(db: VoiceDropDatabase) {
        dbMirror = db
        try {
            _peers.value.forEach { db.upsertFriendMirror(it) }
        } catch (_: Exception) {
        }
    }

    fun listAll(): List<PairedPeer> = _peers.value

    fun listActive(): List<PairedPeer> = _peers.value.filter { !it.isBlocked }

    fun findById(peerId: String): PairedPeer? = _peers.value.firstOrNull { it.peerId == peerId }

    fun findByEd25519PublicKey(pubKey: ByteArray): PairedPeer? =
        _peers.value.firstOrNull { CryptoPrimitives.constantTimeEquals(it.ed25519PublicKey, pubKey) }

    @Synchronized
    fun save(peer: PairedPeer) {
        val current = _peers.value.toMutableList()
        val idx = current.indexOfFirst { it.peerId == peer.peerId }
        if (idx >= 0) current[idx] = peer else current.add(peer)
        persist(current)
    }

    @Synchronized
    fun rename(peerId: String, newCallsign: String) {
        val clean = newCallsign.trim().take(48)
        if (clean.isEmpty()) return
        val current = _peers.value.map { if (it.peerId == peerId) it.copy(callsign = clean) else it }
        persist(current)
    }

    @Synchronized
    fun setBlocked(peerId: String, blocked: Boolean) {
        val current = _peers.value.map { if (it.peerId == peerId) it.copy(isBlocked = blocked) else it }
        persist(current)
    }

    @Synchronized
    fun updateEndpoints(
        peerId: String,
        ipv4: String? = null,
        ipv6: String? = null,
        lan: String? = null,
        seenEpochSec: Long = System.currentTimeMillis() / 1000L
    ) {
        val current = _peers.value.map { p ->
            if (p.peerId == peerId) {
                p.copy(
                    lastKnownEndpoint = ipv4 ?: p.lastKnownEndpoint,
                    lastKnownIpv6Endpoint = ipv6 ?: p.lastKnownIpv6Endpoint,
                    lastKnownLanEndpoint = lan ?: p.lastKnownLanEndpoint,
                    lastSeenEpochSec = seenEpochSec
                )
            } else p
        }
        persist(current)
    }

    @Synchronized
    fun remove(peerId: String) {
        persist(_peers.value.filterNot { it.peerId == peerId })
    }

    @Synchronized
    fun replaceAllFromBackup(restored: List<PairedPeer>) {
        persist(restored)
    }

    private fun persist(list: List<PairedPeer>) {
        val json = serializePeers(list)
        keystore.vault.putString(PREF_PEERS_JSON, json)
        writeSidecar(json)
        val mirror = dbMirror
        if (mirror != null) {
            try {
                val prevIds = _peers.value.map { it.peerId }.toSet()
                val nextIds = list.map { it.peerId }.toSet()
                (prevIds - nextIds).forEach { mirror.deleteFriendMirror(it) }
                list.forEach { mirror.upsertFriendMirror(it) }
            } catch (_: Exception) {
            }
        }
        _peers.value = list
    }

    private fun serializePeers(list: List<PairedPeer>): String {
        val arr = JSONArray()
        for (p in list) {
            val o = JSONObject()
                .put("peerId", p.peerId)
                .put("callsign", p.callsign)
                .put("ed25519Pub", Base64.encodeToString(p.ed25519PublicKey, Base64.NO_WRAP))
                .put("x25519Pub", Base64.encodeToString(p.x25519PublicKey, Base64.NO_WRAP))
                .put("sharedSecret", Base64.encodeToString(p.sharedSecret, Base64.NO_WRAP))
                .put("isBlocked", p.isBlocked)
                .put("pairedAtMs", p.pairedAtMs)
                .put("lastEndpoint", p.lastKnownEndpoint ?: "")
                .put("lastIpv6Endpoint", p.lastKnownIpv6Endpoint ?: "")
                .put("lastLanEndpoint", p.lastKnownLanEndpoint ?: "")
                .put("lastSeenEpochSec", p.lastSeenEpochSec)
            p.mldsa44PublicKey?.takeIf { MlDsa44.isValidPublicKey(it) }?.let {
                o.put("mldsa44Pub", Base64.encodeToString(it, Base64.NO_WRAP))
            }
            arr.put(o)
        }
        return arr.toString()
    }

    private fun parsePeersJson(raw: String?): List<PairedPeer> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = mutableListOf<PairedPeer>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                // One malformed row must not discard the rest of the friends list.
                try {
                    val o = arr.getJSONObject(i)
                    val edPub = Base64.decode(o.getString("ed25519Pub"), Base64.NO_WRAP)
                    val xPub = Base64.decode(o.getString("x25519Pub"), Base64.NO_WRAP)
                    val secret = Base64.decode(o.getString("sharedSecret"), Base64.NO_WRAP)
                    if (edPub.size != 32 || xPub.size != 32 || secret.size != 32) continue
                    val pqPub = o.optString("mldsa44Pub", "").takeIf { it.isNotBlank() }?.let {
                        try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null }
                    }?.takeIf { MlDsa44.isValidPublicKey(it) }
                    out += PairedPeer(
                        peerId = o.getString("peerId"),
                        callsign = o.getString("callsign").take(48),
                        ed25519PublicKey = edPub,
                        x25519PublicKey = xPub,
                        sharedSecret = secret,
                        isBlocked = o.optBoolean("isBlocked", false),
                        pairedAtMs = o.optLong("pairedAtMs", System.currentTimeMillis()),
                        lastKnownEndpoint = o.optString("lastEndpoint").takeIf { it.isNotBlank() },
                        lastKnownIpv6Endpoint = o.optString("lastIpv6Endpoint").takeIf { it.isNotBlank() },
                        lastKnownLanEndpoint = o.optString("lastLanEndpoint").takeIf { it.isNotBlank() },
                        mldsa44PublicKey = pqPub,
                        lastSeenEpochSec = o.optLong("lastSeenEpochSec", 0L)
                    )
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun writeSidecar(json: String) {
        try {
            val sealed = keystore.vault.sealBytes(json.toByteArray(Charsets.UTF_8), SIDECAR_AAD)
            val tmp = File(filesDir, SIDECAR_NAME + ".tmp")
            tmp.writeBytes(sealed)
            val dst = File(filesDir, SIDECAR_NAME)
            if (!tmp.renameTo(dst)) {
                dst.writeBytes(sealed)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun readSidecar(): List<PairedPeer> {
        try {
            val f = File(filesDir, SIDECAR_NAME)
            if (!f.exists()) return emptyList()
            val plain = keystore.vault.openBytes(f.readBytes(), SIDECAR_AAD) ?: return emptyList()
            return parsePeersJson(String(plain, Charsets.UTF_8))
        } catch (_: Exception) {
            return emptyList()
        }
    }

    private fun loadFromSecurePrefs(): List<PairedPeer> {
        val fromVault = try {
            parsePeersJson(keystore.vault.getString(PREF_PEERS_JSON))
        } catch (_: Exception) {
            emptyList()
        }
        if (fromVault.isNotEmpty()) return fromVault
        val recovered = readSidecar()
        if (recovered.isNotEmpty()) {
            try {
                keystore.vault.putString(PREF_PEERS_JSON, serializePeers(recovered))
            } catch (_: Exception) {
            }
            return recovered
        }
        return fromVault
    }

    companion object {
        private const val PREF_PEERS_JSON = "paired_peers_v2"
        private const val SIDECAR_NAME = "friends_v2.bin"
        // Legacy name kept so existing sealed sidecars still decrypt after the Klick rename.
        private val SIDECAR_AAD = "bumptalk-friends-v1".toByteArray(Charsets.UTF_8)
    }
}
