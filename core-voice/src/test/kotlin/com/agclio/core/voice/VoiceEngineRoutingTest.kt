package com.agclio.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoiceEngineRoutingTest {
    @Test fun autoUsesNativeLocalAgyOtherwiseCascaded() {
        assertEquals(VoiceModeEngine.AGY_NATIVE,
            resolveCallVoiceEngine(VoiceModeEngine.AUTO, true, false, false, true))
        assertEquals(VoiceModeEngine.AGENT_CASCADED,
            resolveCallVoiceEngine(VoiceModeEngine.AUTO, true, true, false, true))
        assertEquals(VoiceModeEngine.AGENT_CASCADED,
            resolveCallVoiceEngine(VoiceModeEngine.AUTO, true, false, true, true))
        assertEquals(VoiceModeEngine.AGENT_CASCADED,
            resolveCallVoiceEngine(VoiceModeEngine.AUTO, false, false, false, true))
        assertEquals(VoiceModeEngine.AGENT_CASCADED,
            resolveCallVoiceEngine(VoiceModeEngine.AUTO, true, false, false, false))
    }

    @Test fun codexUsesOriginalNativeOwnerEvenAfterAgyVoiceSelection() {
        for (configured in listOf(VoiceModeEngine.AUTO, VoiceModeEngine.AGY_NATIVE, VoiceModeEngine.CODEX_NATIVE)) {
            assertEquals(VoiceModeEngine.CODEX_NATIVE,
                resolveCallVoiceEngine(configured, false, false, false, true, true, true))
            assertEquals(VoiceModeEngine.AGENT_CASCADED,
                resolveCallVoiceEngine(configured, false, false, true, true, true, true))
            assertEquals(VoiceModeEngine.AGENT_CASCADED,
                resolveCallVoiceEngine(configured, false, true, false, true, true, true))
            assertEquals(VoiceModeEngine.AGENT_CASCADED,
                resolveCallVoiceEngine(configured, false, false, false, true, true, false))
            assertEquals(VoiceModeEngine.AGY_NATIVE,
                resolveCallVoiceEngine(configured, true, false, false, true))
        }
    }

    @Test fun explicitIndependentEngineNeverChangedByAutoRouting() {
        listOf(VoiceModeEngine.AGENT_CASCADED, VoiceModeEngine.OPENAI_REALTIME, VoiceModeEngine.GEMINI_LIVE).forEach { configured ->
            assertEquals(configured, resolveCallVoiceEngine(configured, true, false, false, true))
            assertEquals(configured, resolveCallVoiceEngine(configured, false, false, false, false, true, true))
            assertFalse(allowsCascadedVoiceFallback(configured, configured))
        }
    }

    @Test fun providerNativeFailureCannotFallbackToSystemSpeech() {
        assertFalse(allowsCascadedVoiceFallback(VoiceModeEngine.AUTO, VoiceModeEngine.AGY_NATIVE))
        assertFalse(allowsCascadedVoiceFallback(VoiceModeEngine.AGY_NATIVE, VoiceModeEngine.AGY_NATIVE))
        assertFalse(allowsCascadedVoiceFallback(VoiceModeEngine.AUTO, VoiceModeEngine.CODEX_NATIVE))
    }

    @Test fun officialAgyVoiceDoesNotChangeCallRoutingOrOtherVoicePreferences() {
        val before = VoiceSettings(voiceModeEngine = VoiceModeEngine.CODEX_NATIVE,
            dictationProvider = SttProviderKind.SYSTEM_OFFLINE,
            ttsProvider = TtsProviderKind.SYSTEM_OFFLINE, ttsVoice = "system")
        val selected = before.selectAgyCallVoice("Arlo")
        assertEquals(VoiceModeEngine.CODEX_NATIVE, selected.voiceModeEngine)
        assertEquals("Arlo", selected.agyVoiceName)
        assertEquals(before, selected.copy(agyVoiceName = before.agyVoiceName))
    }
}
