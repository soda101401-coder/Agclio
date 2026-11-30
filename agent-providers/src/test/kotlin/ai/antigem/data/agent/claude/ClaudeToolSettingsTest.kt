package ai.antigem.data.agent.claude

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ClaudeToolSettingsTest {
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
