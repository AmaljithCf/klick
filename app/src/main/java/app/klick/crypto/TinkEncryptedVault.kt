package app.klick.crypto

import android.content.Context
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.nio.charset.StandardCharsets

// Names below keep the legacy "bumptalk" prefix on purpose: they address the on-disk DataStore,
// keyset and master key that already hold this install's secrets, so renaming them would orphan
// the vault. User-facing names and the app itself are "Klick".
private val Context.encryptedVaultDataStore by preferencesDataStore(name = "bumptalk_tink_vault")

/**
 * Modern secret vault replacing deprecated `EncryptedSharedPreferences`.
 *
 * Uses Google Tink 1.24.0 (`AES256_GCM` AEAD keyset protected by Android Keystore)
 * to encrypt the entire JSON vault blob stored inside Jetpack Preferences DataStore.
 */
class TinkEncryptedVault(context: Context) {
    private val appContext = context.applicationContext
    private val aead: Aead
    private val cache: MutableMap<String, String> = mutableMapOf()
    @Volatile private var undecryptableBlobB64: String? = null

    init {
        AeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(appContext, KEYSET_NAME, KEYSET_PREFS)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
        aead = keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        loadAll()
    }

    @Synchronized
    fun getString(key: String, default: String? = null): String? = cache[key] ?: default

    @Synchronized
    fun putString(key: String, value: String) {
        cache[key] = value
        persistAll()
    }

    @Synchronized
    fun putStrings(entries: Map<String, String>) {
        cache.putAll(entries)
        persistAll()
    }

    @Synchronized
    fun remove(key: String) {
        if (cache.remove(key) != null) persistAll()
    }

    private fun loadAll() {
        try {
            val prefs = runBlocking { appContext.encryptedVaultDataStore.data.first() }
            val blobB64 = prefs[VAULT_KEY] ?: return
            val ciphertext = Base64.decode(blobB64, Base64.NO_WRAP)
            val plaintext = aead.decrypt(ciphertext, VAULT_AAD)
            val json = JSONObject(String(plaintext, StandardCharsets.UTF_8))
            CryptoPrimitives.wipe(plaintext)
            val iter = json.keys()
            while (iter.hasNext()) {
                val k = iter.next()
                cache[k] = json.getString(k)
            }
        } catch (e: Exception) {
            // Keep a copy of the unreadable blob: the next write must never destroy the only copy.
            try {
                val prefs = runBlocking { appContext.encryptedVaultDataStore.data.first() }
                undecryptableBlobB64 = prefs[VAULT_KEY]
            } catch (_: Exception) {
            }
            android.util.Log.w("Klick", "tink_vault_load_failed err=${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun preserveUndecryptableBlob() {
        val doomed = undecryptableBlobB64 ?: return
        undecryptableBlobB64 = null
        try {
            val f = java.io.File(appContext.filesDir, "vault_preserved_blob.txt")
            if (!f.exists()) f.writeText(doomed)
        } catch (_: Exception) {
        }
    }

    private fun persistAll() {
        preserveUndecryptableBlob()
        val json = JSONObject()
        for ((k, v) in cache) json.put(k, v)
        val plaintext = json.toString().toByteArray(StandardCharsets.UTF_8)
        try {
            val ciphertext = aead.encrypt(plaintext, VAULT_AAD)
            val encoded = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
            runBlocking {
                appContext.encryptedVaultDataStore.edit { prefs ->
                    prefs[VAULT_KEY] = encoded
                }
            }
        } finally {
            CryptoPrimitives.wipe(plaintext)
        }
    }

    /** Direct AEAD helpers for sealing binary blobs (e.g. per-message wrapped keys). */
    fun sealBytes(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray =
        aead.encrypt(plaintext, associatedData)

    fun openBytes(ciphertext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray? = try {
        aead.decrypt(ciphertext, associatedData)
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val KEYSET_NAME = "bumptalk_tink_keyset_v1"
        private const val KEYSET_PREFS = "bumptalk_tink_keyset_prefs_v1"
        private const val MASTER_KEY_URI = "android-keystore://bumptalk_tink_master_v1"
        private val VAULT_KEY = stringPreferencesKey("encrypted_vault_blob_v1")
        private val VAULT_AAD = "bumptalk-tink-vault-v1".toByteArray(StandardCharsets.UTF_8)
    }
}
