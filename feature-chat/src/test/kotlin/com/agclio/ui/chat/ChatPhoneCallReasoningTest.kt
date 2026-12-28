package com.agclio.ui.chat

import com.agclio.core.voice.VoiceCallThinkingTier
import com.agclio.core.voice.VoiceSettings
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatPhoneCallReasoningTest {
    @Test
    fun usesAdvertisedOffAndLowChoices() {
        val choices = option("high", "low", "none", "minimal")
        assertEquals("none" to VoiceCallThinkingTier.OFF, phoneCallReasoningChoice(choices, VoiceCallThinkingTier.OFF))
        assertEquals("low" to VoiceCallThinkingTier.LOW, phoneCallReasoningChoice(choices, VoiceCallThinkingTier.LOW))
    }

    @Test
    fun fallsBackOnlyToRecognizedLightweightChoices() {
        assertEquals("low" to VoiceCallThinkingTier.LOW, phoneCallReasoningChoice(option("high", "low"), VoiceCallThinkingTier.OFF))
        assertNull(phoneCallReasoningChoice(option("true", "false"), VoiceCallThinkingTier.LOW))
        assertNull(phoneCallReasoningChoice(option("high", "medium"), VoiceCallThinkingTier.OFF))
    }

    @Test
    fun lowUsesMediumThenPreservesCurrentSelection() {
        val settings = VoiceSettings()
        assertEquals("medium" to VoiceCallThinkingTier.MEDIUM,
            phoneCallReasoningChoice(option("high", "none", "medium"), VoiceCallThinkingTier.LOW))
        assertNull(phoneCallReasoningChoice(option("high", "none", "minimal"), VoiceCallThinkingTier.LOW))
        assertEquals("high", workerReasoningEffort(option("high", "minimal", "none"), settings))
        assertEquals("medium", workerReasoningEffort(option("high", "medium"), settings))
        assertEquals("low", workerReasoningEffort(option("high", "medium", "low"), settings))
        assertEquals("high", workerReasoningEffort(option("high", "low"), settings.copy(voiceCallAutoLowThinking = false)))
        assertEquals("none", workerReasoningEffort(option("high", "low", "none"), settings.copy(voiceCallThinkingTier = VoiceCallThinkingTier.OFF)))
    }

    private fun option(vararg ids: String) = AgentControl(
        id = "effort",
        label = "Reasoning",
        selectedId = ids.firstOrNull(),
        choices = ids.map { AgentControlChoice(it, it) },
        category = "reasoning",
    )
}
