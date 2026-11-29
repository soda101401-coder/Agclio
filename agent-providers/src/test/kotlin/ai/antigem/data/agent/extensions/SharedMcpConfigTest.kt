package ai.antigem.data.agent.extensions

import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SharedMcpConfigTest {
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

    @Test fun acpProjectionPreservesPrivateEntriesAndScopesAssignments() {
        val privateServer = buildJsonObject { put("name", "private"); put("command", "private-command") }
        val local = SharedMcpDefinition("demo", command = listOf("node", "server.js"),
            env = mapOf("KEY" to "value"), assignments = setOf(agyAcpAssignment("ubuntu")))
        val legacy = SharedMcpDefinition("legacy", command = listOf("server"),
            assignments = setOf("ubuntu|AGY"))
        val privateServers = JsonArray(listOf(privateServer))
        val result = mergeAgyAcpServers(listOf(local, legacy), "ubuntu", privateServers)
        assertEquals(2, result.size)
        assertEquals(privateServer, result[0])
        val server = result[1].jsonObject
        assertEquals(JsonPrimitive(local.nativeName), server["name"])
        assertEquals(JsonPrimitive("node"), server["command"])
        assertEquals(JsonArray(listOf(buildJsonObject { put("name", "KEY"); put("value", "value") })), server["env"])
        assertEquals(privateServers, mergeAgyAcpServers(listOf(local, legacy), "termux", privateServers))
        val collision = JsonArray(listOf(buildJsonObject { put("name", local.nativeName) }))
        assertTrue(runCatching { mergeAgyAcpServers(listOf(local), "ubuntu", collision) }.isFailure)
    }
}
