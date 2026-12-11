package ai.antigem.data.agent.extensions

import ai.antigem.data.local.RustPublicServices.MemoryMcpEndpoint
import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryMcpTest {
    private val endpoint = MemoryMcpEndpoint(
        url = "http://127.0.0.1:38123/api/mcp/memory",
        headers = mapOf("X-Agclio-Auth" to "1", "X-Agclio-Persistence-Environment" to "linux")
    )

    @Test
    fun everyNativeProjectionUsesTheSameAuthenticatedEndpoint() {
        val claude = memoryMcpConfig(endpoint, AgentKind.CLAUDE)
        val codex = memoryMcpConfig(endpoint, AgentKind.CODEX)
        val openCode = memoryMcpConfig(endpoint, AgentKind.OPENCODE)
        val dsh = memoryMcpConfig(endpoint, AgentKind.DSH)

        assertEquals(JsonPrimitive("http"), claude["type"])
        assertEquals(endpoint.url, claude["url"]?.jsonPrimitive?.content)
        assertEquals(endpoint.url, codex["url"]?.jsonPrimitive?.content)
        assertEquals(endpoint.url, openCode["url"]?.jsonPrimitive?.content)
        assertEquals(endpoint.url, dsh["url"]?.jsonPrimitive?.content)
        assertTrue(memoryMcpMatches(endpoint, AgentKind.CLAUDE, claude))
        assertTrue(memoryMcpMatches(endpoint, AgentKind.CODEX, codex))
        assertTrue(memoryMcpMatches(endpoint, AgentKind.OPENCODE, openCode))
        assertTrue(memoryMcpMatches(endpoint, AgentKind.DSH, dsh))
    }

    @Test
    fun genericAcpProjectionUsesTheSameEndpointAndHeaders() {
        val entry = memoryMcpAcpEntry(endpoint)
        assertEquals(AGCLIO_MEMORY_MCP_NAME, entry["name"]?.jsonPrimitive?.content)
        assertEquals(endpoint.url, entry["url"]?.jsonPrimitive?.content)
        assertEquals(endpoint.headers.keys, entry["headers"]?.jsonArray?.map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }?.toSet())
    }

    @Test
    fun staleOrConflictingConfigurationIsNotConsideredManaged() {
        val current = memoryMcpConfig(endpoint, AgentKind.CODEX)
        val stale = JsonObject(current + ("url" to JsonPrimitive("http://127.0.0.1:38124/api/mcp/memory")))
        val conflict = JsonObject(current + ("http_headers" to buildJsonObject { put("X-Other", "1") }))

        assertTrue(memoryMcpMatches(endpoint, AgentKind.CODEX, current))
        assertFalse(memoryMcpMatches(endpoint, AgentKind.CODEX, stale))
        assertFalse(memoryMcpMatches(endpoint, AgentKind.CODEX, conflict))
        assertTrue(memoryMcpLooksLikeAgclio(stale))
        assertFalse(memoryMcpLooksLikeAgclio(buildJsonObject { put("url", "https://example.com/mcp") }))
        assertFalse(memoryMcpLooksLikeAgclio(buildJsonObject {
            put("url", "https://example.com/api/mcp/memory")
        }))
    }

    @Test
    fun readOnlyHeaderDiffersFromReadWriteProjectionAndStillRecognizesAgclio() {
        val readWrite = MemoryMcpEndpoint(
            url = "http://127.0.0.1:38123/api/mcp/memory",
            headers = mapOf(
                "X-Agclio-Auth" to "1",
                "X-Agclio-Persistence-Environment" to "shared:default",
            ),
        )
        val readOnly = MemoryMcpEndpoint(
            url = readWrite.url,
            headers = readWrite.headers + ("X-Agclio-Memory-Access" to "read-only"),
        )
        val rwConfig = memoryMcpConfig(readWrite, AgentKind.CLAUDE)
        val roConfig = memoryMcpConfig(readOnly, AgentKind.CLAUDE)

        assertTrue(memoryMcpMatches(readWrite, AgentKind.CLAUDE, rwConfig))
        assertTrue(memoryMcpMatches(readOnly, AgentKind.CLAUDE, roConfig))
        assertFalse(memoryMcpMatches(readOnly, AgentKind.CLAUDE, rwConfig))
        assertTrue(memoryMcpLooksLikeAgclio(rwConfig))
        assertTrue(memoryMcpLooksLikeAgclio(roConfig))
    }

    @Test
    fun planMemoryMcpActionCoversAttachRefreshConflictAndRemoval() {
        val current = memoryMcpConfig(endpoint, AgentKind.CODEX)
        val stale = JsonObject(current + ("url" to JsonPrimitive("http://127.0.0.1:38124/api/mcp/memory")))
        val foreign = buildJsonObject { put("url", "https://example.com/mcp") }

        assertEquals(
            MemoryMcpAction.Upsert(endpoint, replacing = false),
            planMemoryMcpAction(AgentKind.CODEX, shouldAttach = true, existingPresent = false, existingConfig = null, resolveEndpoint = { endpoint }),
        )
        assertEquals(
            MemoryMcpAction.NoOp,
            planMemoryMcpAction(AgentKind.CODEX, shouldAttach = true, existingPresent = true, existingConfig = current, resolveEndpoint = { endpoint }),
        )
        assertEquals(
            MemoryMcpAction.Upsert(endpoint, replacing = true),
            planMemoryMcpAction(AgentKind.CODEX, shouldAttach = true, existingPresent = true, existingConfig = stale, resolveEndpoint = { endpoint }),
        )
        assertEquals(
            MemoryMcpAction.NoOp,
            planMemoryMcpAction(AgentKind.CODEX, shouldAttach = true, existingPresent = true, existingConfig = foreign, resolveEndpoint = { endpoint }),
        )
        assertEquals(
            MemoryMcpAction.NoOp,
            planMemoryMcpAction(AgentKind.OPENCODE, shouldAttach = true, existingPresent = true, existingConfig = null, resolveEndpoint = { endpoint }),
        )
        assertEquals(
            MemoryMcpAction.Remove,
            planMemoryMcpAction(AgentKind.CLAUDE, shouldAttach = false, existingPresent = true, existingConfig = current, resolveEndpoint = { endpoint }),
        )
        assertEquals(
            MemoryMcpAction.NoOp,
            planMemoryMcpAction(AgentKind.DSH, shouldAttach = false, existingPresent = true, existingConfig = current, isExistingEnabled = false, resolveEndpoint = { endpoint }),
        )
    }
}
