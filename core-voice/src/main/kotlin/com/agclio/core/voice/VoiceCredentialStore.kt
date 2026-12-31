package com.agclio.core.voice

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
 * Hardware-backed AES-256-GCM credential store for voice provider API keys.
 * Uses an independent AndroidKeyStore key alias and slot-authenticated AAD so
 * ciphertexts cannot be transplanted across credential slots.
 */
internal object VoiceCredentialStore {
    private const val PREFS_NAME = "voice_credentials_v1"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "agclio-voice-credentials-v1"
    private const val ENVELOPE_VERSION: Byte = 1
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val MAX_ENVELOPE_BYTES = 64 * 1024

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun storageKey(slot: VoiceCredentialSlot): String = "enc_${slot.name}"

    private fun aad(slot: VoiceCredentialSlot): ByteArray =
        voiceCredentialAad(slot, VoicePreferences.settings.value.endpointFor(slot))

    private fun secretKey(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    @Synchronized
    fun get(context: Context, slot: VoiceCredentialSlot): String {
        val encoded = prefs(context).getString(storageKey(slot), null) ?: return ""
        if (encoded.isBlank() || encoded.length > MAX_ENVELOPE_BYTES) return ""
        return runCatching {
            val key = secretKey(create = false) ?: return ""
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size < 1 + GCM_IV_LENGTH + 16 || bytes[0] != ENVELOPE_VERSION) {
                return ""
            }
            val iv = bytes.copyOfRange(1, 1 + GCM_IV_LENGTH)
            val ciphertext = bytes.copyOfRange(1 + GCM_IV_LENGTH, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad(slot))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        }.getOrDefault("")
    }

    @Synchronized
    fun set(context: Context, slot: VoiceCredentialSlot, value: String) {
        val trimmed = value.trim()
        val sp = prefs(context)
        if (trimmed.isEmpty()) {
            sp.edit().remove(storageKey(slot)).apply()
            return
        }
        val key = checkNotNull(secretKey(create = true)) {
            "Failed to initialize AndroidKeyStore key for voice credentials"
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad(slot))
        val iv = cipher.iv
        check(iv.size == GCM_IV_LENGTH) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val envelope = byteArrayOf(ENVELOPE_VERSION) + iv + ciphertext
        val encoded = Base64.encodeToString(envelope, Base64.NO_WRAP)
        sp.edit().putString(storageKey(slot), encoded).apply()
    }

    @Synchronized
    fun has(context: Context, slot: VoiceCredentialSlot): Boolean =
        get(context, slot).isNotBlank()

    @Synchronized
    fun clear(context: Context, slot: VoiceCredentialSlot) {
        prefs(context).edit().remove(storageKey(slot)).apply()
    }
}

/** Keep v1 ciphertext compatibility while authenticating the actual slot and endpoint. */
internal fun voiceCredentialAad(slot: VoiceCredentialSlot, endpoint: String): ByteArray =
    ("Agclio voice credential v1|" + slot.name + "|" + endpoint).toByteArray(Charsets.UTF_8)

internal fun VoiceSettings.sharedInputCredentialSlots(endpoint: String): List<VoiceCredentialSlot> =
    if (dictationBaseUrl != endpoint) emptyList()
    else if (voiceModeSttBaseUrl == endpoint) listOf(VoiceCredentialSlot.DICTATION_STT, VoiceCredentialSlot.VOICE_MODE_STT)
    else listOf(VoiceCredentialSlot.DICTATION_STT)

/** Do not run the credential lookup when a captured endpoint has been superseded. */
internal inline fun <T> VoiceSettings.withCredentialEndpoint(
    slot: VoiceCredentialSlot, expected: String, lookup: () -> T,
): T? = if (endpointFor(slot) == expected) lookup() else null
