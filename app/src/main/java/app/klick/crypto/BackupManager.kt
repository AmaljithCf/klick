package app.klick.crypto

import android.util.Base64
import app.klick.data.local.PairedPeer
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class RestoredBackup(
    val callsign: String,
    val ed25519Seed: ByteArray,
    val x25519Private: ByteArray,
    val mldsa44Private: ByteArray?,
    val peers: List<PairedPeer>
)

/**
 * Password-protected backup export/import:
 *  - V3 (export default): Argon2id (RFC 9106) + AES-256-GCM with authenticated header AAD,
 *    carries Ed25519 + X25519 + ML-DSA-44 identity keys and peer ML-DSA-44 public keys
 *  - V2 (legacy read-only, `BUMPTALK_BK_V2`): Argon2id + AES-256-GCM
 *  - V1 (legacy read-only): PBKDF2-HMAC-SHA256 + AES-256-GCM
 */
object BackupManager {
    private const val VERSION_V3 = "KLICK_BK_V3"
    private const val VERSION_V2 = "BUMPTALK_BK_V2"
    private const val VERSION_V1 = "BUMPTALK_BK_V1"
    private const val PBKDF2_ITERATIONS = 120_000

    fun exportEncryptedBackup(passphrase: CharArray, jsonPayload: String): String {
        val salt = CryptoPrimitives.randomBytes(16)
        val iv = CryptoPrimitives.randomBytes(12)
        val memKiB = Argon2id.DEFAULT_MEMORY_KIB
        val iters = Argon2id.DEFAULT_ITERATIONS
        val par = Argon2id.DEFAULT_PARALLELISM

        val passBytes = String(passphrase).toByteArray(StandardCharsets.UTF_8)
        val key = try {
            Argon2id.deriveKey(passBytes, salt, memKiB, iters, par, 32)
        } finally {
            CryptoPrimitives.wipe(passBytes)
        }

        val sB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        val iB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val header = "$VERSION_V3:$memKiB:$iters:$par:$sB64:$iB64"

        val ciphertext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(header.toByteArray(StandardCharsets.UTF_8))
            cipher.doFinal(jsonPayload.toByteArray(StandardCharsets.UTF_8))
        } finally {
            CryptoPrimitives.wipe(key)
        }
        val cB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$header:$cB64"
    }

    fun importEncryptedBackup(passphrase: CharArray, encoded: String): String? {
        val trimmed = encoded.trim()
        val parts = trimmed.split(":")
        return when (parts.firstOrNull()) {
            VERSION_V3, VERSION_V2 -> importV2(passphrase, parts)
            VERSION_V1 -> importV1(passphrase, parts)
            else -> null
        }
    }

    private fun importV2(passphrase: CharArray, parts: List<String>): String? {
        if (parts.size != 7) return null
        val memKiB = parts[1].toIntOrNull() ?: return null
        val iters = parts[2].toIntOrNull() ?: return null
        val par = parts[3].toIntOrNull() ?: return null
        if (memKiB < 8 || memKiB > 262_144 || iters < 1 || iters > 20 || par != 1) return null
        val salt = try { Base64.decode(parts[4], Base64.NO_WRAP) } catch (_: Exception) { return null }
        val iv = try { Base64.decode(parts[5], Base64.NO_WRAP) } catch (_: Exception) { return null }
        val ct = try { Base64.decode(parts[6], Base64.NO_WRAP) } catch (_: Exception) { return null }
        val header = parts.subList(0, 6).joinToString(":")

        val passBytes = String(passphrase).toByteArray(StandardCharsets.UTF_8)
        val key = try {
            Argon2id.deriveKey(passBytes, salt, memKiB, iters, par, 32)
        } finally {
            CryptoPrimitives.wipe(passBytes)
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(header.toByteArray(StandardCharsets.UTF_8))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        } finally {
            CryptoPrimitives.wipe(key)
        }
    }

    private fun importV1(passphrase: CharArray, parts: List<String>): String? {
        if (parts.size != 4) return null
        val salt = try { Base64.decode(parts[1], Base64.DEFAULT) } catch (_: Exception) { return null }
        val iv = try { Base64.decode(parts[2], Base64.DEFAULT) } catch (_: Exception) { return null }
        val ct = try { Base64.decode(parts[3], Base64.DEFAULT) } catch (_: Exception) { return null }
        val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        } finally {
            CryptoPrimitives.wipe(key)
        }
    }

    fun buildBackupJson(
        callsign: String,
        keystore: KeystoreManager,
        peers: List<PairedPeer>
    ): String {
        val (edSeed, xPriv, pqPriv) = keystore.exportIdentitySeeds()
        return try {
            val root = JSONObject()
                .put("v", 3)
                .put("sigScheme", Hybrid.MODE)
                .put("callsign", callsign)
                .put("exportedAtMs", System.currentTimeMillis())
                .put("ed25519Seed", Base64.encodeToString(edSeed, Base64.NO_WRAP))
                .put("x25519Private", Base64.encodeToString(xPriv, Base64.NO_WRAP))
                .put("mldsa44Private", Base64.encodeToString(pqPriv, Base64.NO_WRAP))
            val arr = JSONArray()
            for (p in peers) {
                val peerJson = JSONObject()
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
                p.mldsa44PublicKey?.takeIf { MlDsa44.isValidPublicKey(it) }?.let {
                    peerJson.put("mldsa44Pub", Base64.encodeToString(it, Base64.NO_WRAP))
                }
                arr.put(peerJson)
            }
            root.put("peers", arr).toString()
        } finally {
            CryptoPrimitives.wipe(edSeed)
            CryptoPrimitives.wipe(xPriv)
            CryptoPrimitives.wipe(pqPriv)
        }
    }

    fun parseBackupJson(json: String): RestoredBackup? {
        return try {
            val root = JSONObject(json)
            val callsign = root.getString("callsign").take(24)
            val edSeed = Base64.decode(root.getString("ed25519Seed"), Base64.NO_WRAP)
            val xPriv = Base64.decode(root.getString("x25519Private"), Base64.NO_WRAP)
            if (edSeed.size != Ed25519.SEED_SIZE || xPriv.size != X25519.KEY_SIZE) return null
            val pqPriv = root.optString("mldsa44Private", "").takeIf { it.isNotBlank() }?.let {
                try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null }
            }?.takeIf { MlDsa44.isValidPrivateKey(it) }
            val arr = root.optJSONArray("peers") ?: JSONArray()
            val peers = mutableListOf<PairedPeer>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val edPub = Base64.decode(o.getString("ed25519Pub"), Base64.NO_WRAP)
                val xPub = Base64.decode(o.getString("x25519Pub"), Base64.NO_WRAP)
                val secret = Base64.decode(o.getString("sharedSecret"), Base64.NO_WRAP)
                if (edPub.size != 32 || xPub.size != 32 || secret.size != 32) continue
                val pqPub = o.optString("mldsa44Pub", "").takeIf { it.isNotBlank() }?.let {
                    try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null }
                }?.takeIf { MlDsa44.isValidPublicKey(it) }
                peers += PairedPeer(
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
                    mldsa44PublicKey = pqPub
                )
            }
            RestoredBackup(callsign, edSeed, xPriv, pqPriv, peers)
        } catch (_: Exception) {
            null
        }
    }
}
