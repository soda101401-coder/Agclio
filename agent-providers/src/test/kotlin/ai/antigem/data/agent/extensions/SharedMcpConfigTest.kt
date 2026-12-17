package ai.antigem.data.agent.extensions

import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SharedMcpConfigTest {
    @Test fun nativeNameFitsEveryProviderLimitAndKeepsLegacyAlias() {
        val def = SharedMcpDefinition(
            "android_automation_mcp",
            url = "http://127.0.0.1:8769/android",
            id = "537dea56c9e64440aa3bdd6ccbf82283",
        )
        assertTrue(def.nativeName.matches(Regex("[A-Za-z0-9_-]{1,32}")))
        assertEquals(32, def.nativeName.length)
        assertEquals("agclio_huggingface_0123456789ab", SharedMcpDefinition(
            "huggingface",
            url = "https://example.com/mcp",
            id = "0123456789abcdef0123456789abcdef",
        ).nativeName)
    }

    @Test fun eachProviderReceivesItsNativeTransportShape() {
        val http = SharedMcpDefinition("demo", url = "https://example.com/mcp", headers = mapOf("X-Test" to "abc"))
        assertEquals(JsonPrimitive("https://example.com/mcp"), nativeMcpConfig(http, AgentKind.AGY)["serverUrl"])
        assertEquals(JsonObject(mapOf("X-Test" to JsonPrimitive("abc"))), nativeMcpConfig(http, AgentKind.CODEX)["http_headers"])
        assertEquals(JsonPrimitive("remote"), nativeMcpConfig(http, AgentKind.OPENCODE)["type"])
        assertEquals(JsonPrimitive("http"), nativeMcpConfig(http, AgentKind.CLAUDE)["type"])
        val local = SharedMcpDefinition("demo", command = listOf("node", "server.js"))
        assertEquals(JsonArray(listOf(JsonPrimitive("node"), JsonPrimitive("server.js"))), nativeMcpConfig(local, AgentKind.OPENCODE)["command"])
        assertEquals(JsonPrimitive("node"), nativeMcpConfig(local, AgentKind.CODEX)["command"])
    }

    @Test fun changedNativeConfigCannotBeRemovedAsManaged() {
        val def = SharedMcpDefinition("demo", url = "https://example.com/mcp", headers = mapOf("X-Test" to "abc"))
        val expected = nativeMcpConfig(def, AgentKind.CODEX)
        assertTrue(matchesMcpConfig(expected, expected))
        assertFalse(matchesMcpConfig(expected, JsonObject(expected + ("url" to JsonPrimitive("https://example.com/other")))))
        assertFalse(matchesMcpConfig(expected, JsonObject(expected + ("http_headers" to JsonObject(emptyMap())))))
    }

    @Test fun omittedEmptyNativeFieldsAreAccepted() {
        val def = SharedMcpDefinition("demo", command = listOf("server"))
        val expected = nativeMcpConfig(def, AgentKind.CODEX)
        assertTrue(matchesMcpConfig(expected, JsonObject(mapOf("command" to JsonPrimitive("server")))))
        assertFalse(matchesMcpConfig(expected, JsonObject(mapOf("command" to JsonPrimitive("other")))))
    }
}
