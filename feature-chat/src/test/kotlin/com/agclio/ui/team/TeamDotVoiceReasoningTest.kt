package com.agclio.ui.team

import com.agclio.core.voice.VoiceCallThinkingTier
import com.agclio.core.voice.VoiceSettings
import com.agclio.data.agent.AgentControlChoice
import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class TeamDotVoiceReasoningTest {
    private val owner = TeamDotReasoningOwner(AgentKind.CODEX, "fast", "profile", "runtime",
        "identity", Any(), "account")
    private val directory = TeamDotReasoningOption(owner, "effort", "Effort", "high",
        listOf(AgentControlChoice("none", "Off"), AgentControlChoice("low", "Low"), AgentControlChoice("high", "High")),
        nativeDefaultChoiceId = "low")

    @Test fun textAndDictationKeepOwnManualChoice() {
        assertEquals("high", dotTurnManualEffort("high", null, directory))
        assertEquals("", dotTurnManualEffort("", null, directory))
    }

    @Test fun actualCallNeverInheritsTextHigh() {
        assertEquals("low", dotTurnManualEffort("high", VoiceSettings(), directory))
        assertEquals("none", dotTurnManualEffort("high", VoiceSettings(voiceCallThinkingTier = VoiceCallThinkingTier.OFF), directory))
    }

    @Test fun unknownVoiceDirectoryFallsBackToLowNotTextChoice() {
        assertEquals("low", dotTurnManualEffort("high", VoiceSettings(), null))
        assertEquals("low", dotTurnManualEffort("high", VoiceSettings(voiceCallAutoLowThinking = false), directory))
    }
}
