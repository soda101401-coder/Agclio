package ai.antigem.data.local

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AES-256-GCM secret store backed by AndroidKeyStore.
 * Binds each ciphertext to its (namespace, key) pair via GCM AAD so
 * stored secrets cannot be transplanted across slots.
 */
object KeystoreSecretPrefs {
    private const val PREFS_NAME = "agclio_keystore_secrets_v1"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "agclio-secret-prefs-v1"
    private const val ENVELOPE_VERSION: Byte = 1
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val MAX_ENVELOPE_BYTES = 64 * 1024

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun storageKey(namespace: String, key: String): String = "enc_${namespace}_$key"

    private fun aad(namespace: String, key: String): ByteArray =
        "Agclio secret prefs v1|$namespace|$key".toByteArray(Charsets.UTF_8)

    private fun secretKey(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    @Synchronized
    fun get(context: Context, namespace: String, key: String): String {
        val encoded = prefs(context).getString(storageKey(namespace, key), null) ?: return ""
        if (encoded.isBlank() || encoded.length > MAX_ENVELOPE_BYTES) return ""
        return runCatching {
            val secret = secretKey(create = false) ?: return ""
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size < 1 + GCM_IV_LENGTH + 16 || bytes[0] != ENVELOPE_VERSION) return ""
            val iv = bytes.copyOfRange(1, 1 + GCM_IV_LENGTH)
            val ciphertext = bytes.copyOfRange(1 + GCM_IV_LENGTH, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad(namespace, key))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        }.getOrDefault("")
    }

    @Synchronized
    fun set(context: Context, namespace: String, key: String, value: String) {
        val trimmed = value.trim()
        val sp = prefs(context)
        val slot = storageKey(namespace, key)
        if (trimmed.isEmpty()) {
            sp.edit().remove(slot).apply()
            return
        }
        val secret = checkNotNull(secretKey(create = true)) {
            "Failed to initialize AndroidKeyStore key for secret prefs"
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(aad(namespace, key))
        val iv = cipher.iv
        check(iv.size == GCM_IV_LENGTH) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val envelope = byteArrayOf(ENVELOPE_VERSION) + iv + ciphertext
        sp.edit().putString(slot, Base64.encodeToString(envelope, Base64.NO_WRAP)).apply()
    }

    /**
     * Reads an encrypted secret, transparently migrating and scrubbing a legacy plaintext
     * SharedPreferences entry on first access.
     */
    @Synchronized
    fun getOrMigratePlaintext(
        context: Context,
        legacyPrefs: SharedPreferences,
        legacyKey: String,
        namespace: String,
        key: String,
    ): String {
        val existing = get(context, namespace, key)
        if (existing.isNotEmpty()) {
            if (legacyPrefs.contains(legacyKey)) {
                legacyPrefs.edit().remove(legacyKey).apply()
            }
            return existing
        }
        val legacy = legacyPrefs.getString(legacyKey, "")?.trim().orEmpty()
        if (legacy.isEmpty()) return ""
        runCatching {
            set(context, namespace, key, legacy)
            legacyPrefs.edit().remove(legacyKey).apply()
        }
        return legacy
    }
}
