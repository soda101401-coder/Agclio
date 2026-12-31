package com.agclio.ui.settings

import com.agclio.core.voice.VoiceModeEngine
import com.agclio.core.voice.VoiceSettings
import com.agclio.domain.model.AgentKind
import org.junit.Assert.*
import org.junit.Test

class VoiceSettingsPresentationTest {
    @Test fun nativeModesSharePresentationWithoutOverwritingOldPreference() {
        for (legacy in listOf(VoiceModeEngine.AUTO, VoiceModeEngine.AGY_NATIVE, VoiceModeEngine.CODEX_NATIVE)) {
            val config = VoiceSettings(voiceModeEngine = legacy)
            assertEquals(VoiceModeEngine.AUTO, legacy.callMethod)
            assertSame(config, config.selectCallMethod(VoiceModeEngine.AUTO))
            assertEquals(VoiceModeEngine.AGENT_CASCADED, config.selectCallMethod(VoiceModeEngine.AGENT_CASCADED).voiceModeEngine)
        }
        val external = VoiceSettings(voiceModeEngine = VoiceModeEngine.GEMINI_LIVE)
        assertEquals(VoiceModeEngine.AUTO, external.selectCallMethod(VoiceModeEngine.AUTO).voiceModeEngine)
    }

    @Test fun nativeOptionsOnlyReflectEnabledProviders() {
        assertTrue(enabledNativeVoiceProviders(setOf(AgentKind.CLAUDE, AgentKind.DSH)).isEmpty())
        assertEquals(listOf(AgentKind.CODEX), enabledNativeVoiceProviders(setOf(AgentKind.CODEX, AgentKind.OPENCODE)))
        assertEquals(listOf(AgentKind.AGY, AgentKind.CODEX), enabledNativeVoiceProviders(setOf(AgentKind.AGY, AgentKind.CODEX)))
    }
}
