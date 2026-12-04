package ai.antigem.data.agent.claude

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ClaudeToolSettingsTest {
    @Test fun modelPresentationPreservesNativeIdAndUsesReportedAlias() {
        val model = ClaudeModelInfo("default", resolvedModel = "claude-opus-5",
            displayName = "Default (recommended)", description = "Opus 5 · Best for complex tasks")
        assertEquals("Default (Opus 5)", model.presentationName())
        assertEquals("default", model.value)
        assertEquals("Default (claude-opus-5)", model.copy(description = "").presentationName())
        assertEquals("Sonnet", model.copy(value = "sonnet", displayName = "Sonnet").presentationName())
    }

    @Test fun preservesOtherEnvironmentAndSettings() {
        val old = Json.parseToJsonElement("""{"env":{"OTHER":"keep"},"sandbox":{"enabled":true}}""").jsonObject
        val enabled = requireNotNull(ClaudeToolSettings.systemRipgrep(old, true))
        assertEquals(JsonPrimitive("0"), enabled["env"]!!.jsonObject["USE_BUILTIN_RIPGREP"])
        assertEquals(JsonPrimitive("keep"), enabled["env"]!!.jsonObject["OTHER"])
        assertEquals(old["sandbox"], enabled["sandbox"])
        assertEquals(old, ClaudeToolSettings.systemRipgrep(enabled, false))
    }

    @Test fun refusesUnrecognizedConfig() {
        assertNull(ClaudeToolSettings.systemRipgrep(Json.parseToJsonElement("""{"env":[]}""").jsonObject, true))
        assertNull(ClaudeToolSettings.systemRipgrep(Json.parseToJsonElement("""{"env":{"USE_BUILTIN_RIPGREP":0}}""").jsonObject, true))
        val explicit = Json.parseToJsonElement("""{"env":{"USE_BUILTIN_RIPGREP":"1"}}""").jsonObject
        assertEquals(explicit, ClaudeToolSettings.systemRipgrep(explicit, false))
    }
}
