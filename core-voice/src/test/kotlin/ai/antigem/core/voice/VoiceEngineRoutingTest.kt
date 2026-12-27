package ai.antigem.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun explicitEngineNeverChangedByAutoRouting() {
        VoiceModeEngine.entries.filter { it != VoiceModeEngine.AUTO }.forEach { configured ->
            assertEquals(configured, resolveCallVoiceEngine(configured, true, false, false, true))
            assertEquals(configured, resolveCallVoiceEngine(configured, true, true, false, false))
            assertFalse(allowsCascadedVoiceFallback(configured, configured))
        }
    }

    @Test fun nativeAgyFailureCannotFallbackToSystemSpeech() {
        assertFalse(allowsCascadedVoiceFallback(VoiceModeEngine.AUTO, VoiceModeEngine.AGY_NATIVE))
        assertFalse(allowsCascadedVoiceFallback(VoiceModeEngine.AGY_NATIVE, VoiceModeEngine.AGY_NATIVE))
        assertTrue(allowsCascadedVoiceFallback(VoiceModeEngine.AUTO, VoiceModeEngine.CODEX_NATIVE))
    }

    @Test fun officialVoiceSelectsNativeCallWithoutChangingDictationOrReadAloud() {
        val before = VoiceSettings(dictationProvider = SttProviderKind.SYSTEM_OFFLINE,
            ttsProvider = TtsProviderKind.SYSTEM_OFFLINE, ttsVoice = "system")
        val selected = before.selectAgyCallVoice("Arlo")
        assertEquals(VoiceModeEngine.AGY_NATIVE, selected.voiceModeEngine)
        assertEquals("Arlo", selected.agyVoiceName)
        assertEquals(before, selected.copy(voiceModeEngine = before.voiceModeEngine, agyVoiceName = before.agyVoiceName))
    }
}
