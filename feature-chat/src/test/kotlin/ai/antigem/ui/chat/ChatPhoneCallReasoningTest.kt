package ai.antigem.ui.chat

import ai.antigem.core.voice.VoiceCallThinkingTier
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatPhoneCallReasoningTest {
    @Test
    fun usesAdvertisedOffAndLowChoices() {
        val choices = option("high", "low", "none", "minimal")
        assertEquals("none" to VoiceCallThinkingTier.OFF, phoneCallReasoningChoice(choices, VoiceCallThinkingTier.OFF))
        assertEquals("minimal" to VoiceCallThinkingTier.LOW, phoneCallReasoningChoice(choices, VoiceCallThinkingTier.LOW))
    }

    @Test
    fun fallsBackOnlyToRecognizedLightweightChoices() {
        assertEquals("low" to VoiceCallThinkingTier.LOW, phoneCallReasoningChoice(option("high", "low"), VoiceCallThinkingTier.OFF))
        assertEquals("false" to VoiceCallThinkingTier.OFF, phoneCallReasoningChoice(option("true", "false"), VoiceCallThinkingTier.LOW))
        assertNull(phoneCallReasoningChoice(option("high", "medium"), VoiceCallThinkingTier.OFF))
    }

    private fun option(vararg ids: String) = AgentControl(
        id = "effort",
        label = "Reasoning",
        selectedId = ids.firstOrNull(),
        choices = ids.map { AgentControlChoice(it, it) },
        category = "reasoning",
    )
}
