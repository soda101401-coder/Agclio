package com.agclio.core.voice

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class VoiceEndpointCredentialTest {
    @Test fun endpointAndSlotAuthenticateTheCiphertext() {
        val endpoint = "https://first.invalid/v1"
        val slot = VoiceCredentialSlot.DICTATION_STT
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val encrypt = Cipher.getInstance("AES/GCM/NoPadding")
        encrypt.init(Cipher.ENCRYPT_MODE, key)
        encrypt.updateAAD(voiceCredentialAad(slot, endpoint))
        val bytes = encrypt.doFinal("fake test key".toByteArray())
        fun decrypt(s: VoiceCredentialSlot, url: String): Result<String> = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypt.iv))
            cipher.updateAAD(voiceCredentialAad(s, url))
            cipher.doFinal(bytes).decodeToString()
        }
        assertEquals("fake test key", decrypt(slot, endpoint).getOrThrow())
        assertTrue(decrypt(slot, "https://second.invalid/v1").isFailure)
        assertTrue(decrypt(VoiceCredentialSlot.VOICE_MODE_TTS, endpoint).isFailure)
        assertArrayEquals("Agclio voice credential v1|DICTATION_STT|$endpoint".toByteArray(), voiceCredentialAad(slot, endpoint))
    }

    @Test fun capturedRequestCannotReadNewEndpointKey() {
        val old = VoiceSettings(dictationBaseUrl = "https://old.invalid/v1")
        val updated = old.copy(dictationBaseUrl = "https://new.invalid/v1")
        var lookedUp = false
        val slot = VoiceCredentialSlot.DICTATION_STT
        assertNull(updated.withCredentialEndpoint(slot, old.endpointFor(slot)) {
            lookedUp = true
            "new scoped key"
        })
        assertFalse(lookedUp)
        assertEquals("new scoped key", updated.withCredentialEndpoint(slot, updated.endpointFor(slot)) { "new scoped key" })
    }

    @Test fun sharedInputKeyDoesNotCrossLegacyDivergentEndpoints() {
        val input = "https://input.invalid/v1"
        val config = VoiceSettings(dictationBaseUrl = input, voiceModeSttBaseUrl = "https://other.invalid/v1")
        assertEquals(listOf(VoiceCredentialSlot.DICTATION_STT), config.sharedInputCredentialSlots(input))
        assertTrue(config.sharedInputCredentialSlots("https://old.invalid/v1").isEmpty())
        assertEquals(listOf(VoiceCredentialSlot.DICTATION_STT, VoiceCredentialSlot.VOICE_MODE_STT),
            config.copy(voiceModeSttBaseUrl = input).sharedInputCredentialSlots(input))
    }

    @Test fun realtimeUsesCapturedEndpointAndSeparateCredential() {
        val old = VoiceSettings(realtimeBaseUrl = "wss://first.invalid")
        val changed = old.copy(realtimeBaseUrl = "wss://second.invalid")
        val slot = VoiceCredentialSlot.OPENAI_REALTIME
        assertNull(changed.withCredentialEndpoint(slot, old.endpointFor(slot)) { error("must not read the new key") })
        assertEquals("gemini", changed.withCredentialEndpoint(VoiceCredentialSlot.GEMINI_LIVE,
            old.endpointFor(VoiceCredentialSlot.GEMINI_LIVE)) { "gemini" })
    }
}
