package app.klick.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore

data class LocalIdentity(
    val ed25519PublicKey: ByteArray,
    val x25519PublicKey: ByteArray,
    val mldsa44PublicKey: ByteArray,
    val ed25519FingerprintHex: String,
    val x25519FingerprintHex: String,
    val mldsa44FingerprintHex: String,
    val strongBoxBacked: Boolean
)

/**
 * Hardware-backed identity & key storage powered by **Google Tink 1.24.0 + Jetpack DataStore**.
 *
 * - Generates Ed25519 signing, X25519 key-agreement and ML-DSA-44 (FIPS 204) post-quantum
 *   signing keypairs on first launch; long-term signatures are hybrid Ed25519 + ML-DSA-44.
 * - Uses Tink AES256-GCM AEAD (backed by Android Keystore) to seal all private keys,
 *   paired peer secrets, SQLCipher database passphrase, and per-message wrapped keys.
 * - Never writes raw private keys to logs, plaintext SQLite, or Android backups.
 */
class KeystoreManager(context: Context) {
    private val appContext = context.applicationContext

    val isStrongBoxBacked: Boolean = detectStrongBox()

    val vault: TinkEncryptedVault = TinkEncryptedVault(appContext)

    init {
        ensureIdentityKeypairs()
    }

    private fun detectStrongBox(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    /** Returns (creating once) a random 32-byte passphrase for SQLCipher AES-256 DB encryption. */
    @Synchronized
    fun getOrCreateDatabaseKey(): ByteArray {
        val existingB64 = vault.getString(KEY_SQLCIPHER_PASS)
        if (!existingB64.isNullOrBlank()) {
            val decoded = try { Base64.decode(existingB64, Base64.NO_WRAP) } catch (_: Exception) { null }
            if (decoded != null && decoded.size == 32) return decoded
        }
        val fresh = CryptoPrimitives.randomBytes(32)
        vault.putString(KEY_SQLCIPHER_PASS, Base64.encodeToString(fresh, Base64.NO_WRAP))
        writeIdentitySidecar()
        return fresh
    }

    @Synchronized
    fun ensureIdentityKeypairs(): LocalIdentity {
        var edSeedB64 = vault.getString(KEY_ED25519_SEED)
        var xPrivB64 = vault.getString(KEY_X25519_PRIV)
        var edPubB64 = vault.getString(KEY_ED25519_PUB)
        var xPubB64 = vault.getString(KEY_X25519_PUB)

        if (edSeedB64.isNullOrBlank() || xPrivB64.isNullOrBlank() || edPubB64.isNullOrBlank() || xPubB64.isNullOrBlank()) {
            // Vault entries missing (e.g. vault blob unreadable): recover before minting a new identity.
            restoreIdentityFromSidecar()
            edSeedB64 = vault.getString(KEY_ED25519_SEED)
            xPrivB64 = vault.getString(KEY_X25519_PRIV)
            edPubB64 = vault.getString(KEY_ED25519_PUB)
            xPubB64 = vault.getString(KEY_X25519_PUB)
        }

        if (edSeedB64.isNullOrBlank() || xPrivB64.isNullOrBlank() || edPubB64.isNullOrBlank() || xPubB64.isNullOrBlank()) {
            val edSeed = Ed25519.generateSeed()
            val edPub = Ed25519.publicFromSeed(edSeed)
            val xPriv = X25519.generatePrivateKey()
            val xPub = X25519.publicFromPrivate(xPriv)

            edSeedB64 = Base64.encodeToString(edSeed, Base64.NO_WRAP)
            edPubB64 = Base64.encodeToString(edPub, Base64.NO_WRAP)
            xPrivB64 = Base64.encodeToString(xPriv, Base64.NO_WRAP)
            xPubB64 = Base64.encodeToString(xPub, Base64.NO_WRAP)

            vault.putStrings(
                mapOf(
                    KEY_ED25519_SEED to edSeedB64,
                    KEY_ED25519_PUB to edPubB64,
                    KEY_X25519_PRIV to xPrivB64,
                    KEY_X25519_PUB to xPubB64
                )
            )

            CryptoPrimitives.wipe(edSeed)
            CryptoPrimitives.wipe(xPriv)
        }
        writeIdentitySidecar()

        val edPub = Base64.decode(edPubB64, Base64.NO_WRAP)
        val xPub = Base64.decode(xPubB64, Base64.NO_WRAP)
        val pqPub = ensureMldsa44Keypair()
        return LocalIdentity(
            ed25519PublicKey = edPub,
            x25519PublicKey = xPub,
            mldsa44PublicKey = pqPub,
            ed25519FingerprintHex = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(edPub)),
            x25519FingerprintHex = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(xPub)),
            mldsa44FingerprintHex = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(pqPub)),
            strongBoxBacked = isStrongBoxBacked
        )
    }

    /**
     * Returns the ML-DSA-44 public key, minting the post-quantum keypair on first run after
     * upgrade so existing Ed25519/X25519 identities and paired friends stay valid.
     */
    @Synchronized
    private fun ensureMldsa44Keypair(): ByteArray {
        val privB64 = vault.getString(KEY_MLDSA44_PRIV)
        val pubB64 = vault.getString(KEY_MLDSA44_PUB)
        val storedPriv = try { privB64?.let { Base64.decode(it, Base64.NO_WRAP) } } catch (_: Exception) { null }
        val storedPub = try { pubB64?.let { Base64.decode(it, Base64.NO_WRAP) } } catch (_: Exception) { null }
        val derivedPub = storedPriv?.takeIf { MlDsa44.isValidPrivateKey(it) }?.let { MlDsa44.publicFromPrivate(it) }
        if (derivedPub != null && storedPub != null && storedPub.contentEquals(derivedPub)) {
            return storedPub
        }
        val (pqPriv, pqPub) = MlDsa44.generateKeyPair()
        try {
            vault.putStrings(
                mapOf(
                    KEY_MLDSA44_PRIV to Base64.encodeToString(pqPriv, Base64.NO_WRAP),
                    KEY_MLDSA44_PUB to Base64.encodeToString(pqPub, Base64.NO_WRAP)
                )
            )
        } finally {
            CryptoPrimitives.wipe(pqPriv)
        }
        writeIdentitySidecar()
        return pqPub
    }

    fun localIdentity(): LocalIdentity = ensureIdentityKeypairs()

    fun getPublicFingerprint(): String = CryptoPrimitives.toFingerprintColonHex(
        CryptoPrimitives.fromHex(localIdentity().ed25519FingerprintHex) ?: ByteArray(0)
    )

    fun ed25519Sign(message: ByteArray): ByteArray {
        val seed = readEd25519Seed()
        return try {
            Ed25519.sign(seed, message)
        } finally {
            CryptoPrimitives.wipe(seed)
        }
    }

    fun mldsa44Sign(message: ByteArray): ByteArray {
        val priv = readMldsa44Private()
        return try {
            MlDsa44.sign(priv, message)
        } finally {
            CryptoPrimitives.wipe(priv)
        }
    }

    /** Signs the same canonical bytes with both Ed25519 and ML-DSA-44 (FIPS 204). */
    fun hybridSign(message: ByteArray): HybridSignature =
        HybridSignature(ed25519Sign(message), mldsa44Sign(message))

    fun x25519Agree(remotePublicKey: ByteArray): ByteArray {
        val priv = readX25519Private()
        return try {
            val secret = X25519.scalarMult(priv, remotePublicKey)
            require(!X25519.isAllZero(secret)) { "Rejected low-order X25519 public key" }
            secret
        } finally {
            CryptoPrimitives.wipe(priv)
        }
    }

    /** Only for encrypted backup export (Argon2id + AES-256-GCM). */
    internal fun exportIdentitySeeds(): Triple<ByteArray, ByteArray, ByteArray> =
        Triple(readEd25519Seed(), readX25519Private(), readMldsa44Private())

    /** Only for encrypted backup restore. */
    @Synchronized
    internal fun importIdentitySeeds(
        ed25519Seed: ByteArray,
        x25519Private: ByteArray,
        mldsa44Private: ByteArray? = null
    ) {
        require(ed25519Seed.size == Ed25519.SEED_SIZE)
        require(x25519Private.size == X25519.KEY_SIZE)
        val edPub = Ed25519.publicFromSeed(ed25519Seed)
        val xPub = X25519.publicFromPrivate(x25519Private)
        val restoredPqPub = mldsa44Private?.takeIf { MlDsa44.isValidPrivateKey(it) }?.let { MlDsa44.publicFromPrivate(it) }
        val pqPriv: ByteArray
        val pqPub: ByteArray
        if (mldsa44Private != null && restoredPqPub != null) {
            pqPriv = mldsa44Private
            pqPub = restoredPqPub
        } else {
            val pair = MlDsa44.generateKeyPair()
            pqPriv = pair.first
            pqPub = pair.second
        }
        try {
            vault.putStrings(
                mapOf(
                    KEY_ED25519_SEED to Base64.encodeToString(ed25519Seed, Base64.NO_WRAP),
                    KEY_ED25519_PUB to Base64.encodeToString(edPub, Base64.NO_WRAP),
                    KEY_X25519_PRIV to Base64.encodeToString(x25519Private, Base64.NO_WRAP),
                    KEY_X25519_PUB to Base64.encodeToString(xPub, Base64.NO_WRAP),
                    KEY_MLDSA44_PRIV to Base64.encodeToString(pqPriv, Base64.NO_WRAP),
                    KEY_MLDSA44_PUB to Base64.encodeToString(pqPub, Base64.NO_WRAP)
                )
            )
        } finally {
            if (pqPriv !== mldsa44Private) CryptoPrimitives.wipe(pqPriv)
        }
        writeIdentitySidecar()
    }

    /**
     * Sealed copy of the identity seeds and SQLCipher DB key kept outside the vault blob, so a
     * vault read failure repairs instead of minting a brand-new identity and stranding friends.
     */
    @Synchronized
    private fun writeIdentitySidecar() {
        try {
            val json = JSONObject()
            for (k in SIDECAR_KEYS) {
                vault.getString(k)?.takeIf { it.isNotBlank() }?.let { json.put(k, it) }
            }
            if (json.length() == 0) return
            val sealed = vault.sealBytes(json.toString().toByteArray(Charsets.UTF_8), SIDECAR_AAD)
            val tmp = File(appContext.filesDir, SIDECAR_NAME + ".tmp")
            tmp.writeBytes(sealed)
            val dst = File(appContext.filesDir, SIDECAR_NAME)
            if (!tmp.renameTo(dst)) {
                dst.writeBytes(sealed)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun restoreIdentityFromSidecar() {
        try {
            val f = File(appContext.filesDir, SIDECAR_NAME)
            if (!f.exists()) return
            val plain = vault.openBytes(f.readBytes(), SIDECAR_AAD) ?: return
            val json = JSONObject(String(plain, Charsets.UTF_8))
            val restored = mutableMapOf<String, String>()
            for (k in SIDECAR_KEYS) {
                val v = json.optString(k, "")
                if (v.isNotBlank()) restored[k] = v
            }
            val hasIdentity = listOf(KEY_ED25519_SEED, KEY_ED25519_PUB, KEY_X25519_PRIV, KEY_X25519_PUB).all { restored.containsKey(it) }
            if (hasIdentity) vault.putStrings(restored)
        } catch (_: Exception) {
        }
    }

    /** Wraps a 32-byte per-message ephemeral key via Tink AES256-GCM (Keystore-backed). */
    fun wrapKey(rawKey: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray =
        vault.sealBytes(rawKey, associatedData)

    fun unwrapKey(wrapped: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray? =
        vault.openBytes(wrapped, associatedData)

    private fun readEd25519Seed(): ByteArray {
        val b64 = vault.getString(KEY_ED25519_SEED) ?: error("Ed25519 identity key missing")
        return Base64.decode(b64, Base64.NO_WRAP)
    }

    private fun readX25519Private(): ByteArray {
        val b64 = vault.getString(KEY_X25519_PRIV) ?: error("X25519 identity key missing")
        return Base64.decode(b64, Base64.NO_WRAP)
    }

    private fun readMldsa44Private(): ByteArray {
        val b64 = vault.getString(KEY_MLDSA44_PRIV) ?: error("ML-DSA-44 identity key missing")
        return Base64.decode(b64, Base64.NO_WRAP)
    }

    companion object {
        private const val KEY_ED25519_SEED = "id_ed25519_seed"
        private const val KEY_ED25519_PUB = "id_ed25519_pub"
        private const val KEY_X25519_PRIV = "id_x25519_priv"
        private const val KEY_X25519_PUB = "id_x25519_pub"
        private const val KEY_MLDSA44_PRIV = "id_mldsa44_priv"
        private const val KEY_MLDSA44_PUB = "id_mldsa44_pub"
        private const val KEY_SQLCIPHER_PASS = "sqlcipher_db_key_v1"
        private const val SIDECAR_NAME = "identity_v1.bin"
        // Legacy name kept so existing sealed sidecars still decrypt after the Klick rename.
        private val SIDECAR_AAD = "bumptalk-identity-v1".toByteArray(Charsets.UTF_8)
        private val SIDECAR_KEYS = listOf(
            KEY_ED25519_SEED, KEY_ED25519_PUB, KEY_X25519_PRIV, KEY_X25519_PUB,
            KEY_MLDSA44_PRIV, KEY_MLDSA44_PUB, KEY_SQLCIPHER_PASS
        )

        val SAS_EMOJI_PALETTE = listOf(
            "🦊", "⚡", "🛰️", "🔒", "🌊", "🦉", "🔥", "🧭",
            "🎯", "🌵", "💎", "🌙", "📡", "🛡️", "🍀", "🐬",
            "🐺", "🐢", "🦋", "🐝", "🦚", "🦦", "🦄", "🐧",
            "🦒", "🦢", "🐇", "🦀", "🐼", "🐞", "🦕", "☀️"
        )

        fun deriveSasEmojis(sasBytes: ByteArray): List<String> {
            val digest = CryptoPrimitives.sha256(CryptoPrimitives.concat("klick-sas-emoji".toByteArray(), sasBytes))
            return (0 until 4).map { idx ->
                SAS_EMOJI_PALETTE[(digest[idx].toInt() and 0xFF) % SAS_EMOJI_PALETTE.size]
            }
        }

        fun deriveSasNumeric(sasBytes: ByteArray): String {
            val digest = CryptoPrimitives.sha256(CryptoPrimitives.concat("klick-sas-num".toByteArray(), sasBytes))
            val num = ((digest[0].toInt() and 0xFF) shl 16) or
                ((digest[1].toInt() and 0xFF) shl 8) or
                (digest[2].toInt() and 0xFF)
            return (num % 1_000_000).toString().padStart(6, '0')
        }
    }
}
