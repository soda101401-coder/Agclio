package ai.antigem.data.agent.claude

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ClaudeModelEffortTest {
    @Test fun pinnedDefaultModelIsShownWithoutReplacingItWithALiveAlias() {
        val alias = ClaudeModelInfo(value = "opus", resolvedModel = "claude-opus-fixed")
        val choices = claudeDefaultModelChoices(listOf(alias), "claude-opus-fixed", "Default")
        assertEquals(listOf("opus", "default", "claude-opus-fixed"), choices.map { it.id })
        assertEquals("claude-opus-fixed", choices.last().label)
    }

    @Test fun selectedAliasAndNativeDefaultRemainSingleChoices() {
        val catalog = listOf(ClaudeModelInfo(value = "opus"), ClaudeModelInfo(value = "default"))
        for (model in listOf("opus", "default")) {
            assertEquals(listOf("opus", "default"), claudeDefaultModelChoices(catalog, model, "Default").map { it.id })
        }
    }

    @Test fun resolvedModelSettingWinsAndWritingPreservesOtherModels() {
        val settings = Json.parseToJsonElement("""{"effortLevel":"medium","modelSettings":{"opus[1m]":{"effortLevel":"high","other":true},"sonnet":{"effortLevel":"low"}}}""").jsonObject
        val info = ClaudeModelInfo(value = "opus", resolvedModel = "opus-1m")
        assertEquals("high", claudeConfiguredEffort(settings, info, "opus"))
        val next = claudeWriteConfiguredEffort(settings, info, "opus", JsonPrimitive("max"))
        assertEquals("max", claudeConfiguredEffort(next, info, "opus"))
        assertEquals(Json.parseToJsonElement("""{"effortLevel":"medium","modelSettings":{"opus[1m]":{"effortLevel":"max","other":true},"sonnet":{"effortLevel":"low"}}}"""), next)
        assertEquals("medium", claudeConfiguredEffort(claudeWriteConfiguredEffort(next, info, "opus", null), info, "opus"))
    }
}
