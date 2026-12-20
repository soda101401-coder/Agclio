package ai.antigem.data.agent.extensions

import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPreviewMcpSyncTest {

    private val sampleEndpoint = WebPreviewMcpEndpoint(
        url = "http://127.0.0.1:20817/web-preview",
        headers = mapOf("X-Device-Id" to "dev-123"),
    )

    @Test
    fun `acp entry carries http type name url and sorted headers`() {
        val entry = webPreviewMcpAcpEntry(sampleEndpoint)
        assertEquals("http", entry["type"]?.jsonPrimitive?.content)
        assertEquals(WEB_PREVIEW_MCP_NAME, entry["name"]?.jsonPrimitive?.content)
        assertEquals(sampleEndpoint.url, entry["url"]?.jsonPrimitive?.content)
    }

    @Test
    fun `looksLikeAgclio matches only loopback web-preview urls`() {
        assertTrue(webPreviewMcpLooksLikeAgclio(buildJsonObject {
            put("url", "http://127.0.0.1:20817/web-preview")
        }))
        assertTrue(webPreviewMcpLooksLikeAgclio(buildJsonObject {
            put("serverUrl", "http://localhost:20817/web-preview/")
        }))
        assertFalse(webPreviewMcpLooksLikeAgclio(buildJsonObject {
            put("url", "https://example.com/web-preview")
        }))
        assertFalse(webPreviewMcpLooksLikeAgclio(buildJsonObject {
            put("url", "http://127.0.0.1:20817/terminal")
        }))
    }

    @Test
    fun `plan upserts when enabled and removes agclio entry when disabled`() {
        val upsert = planWebPreviewMcpAction(
            agent = AgentKind.CODEX,
            shouldAttach = true,
            existingPresent = false,
            existingConfig = null,
            resolveEndpoint = { sampleEndpoint },
        )
        assertTrue(upsert is WebPreviewMcpAction.Upsert)

        val managedConfig: JsonObject = webPreviewMcpConfig(sampleEndpoint, AgentKind.CODEX)
        val noOpWhenMatched = planWebPreviewMcpAction(
            agent = AgentKind.CODEX,
            shouldAttach = true,
            existingPresent = true,
            existingConfig = managedConfig,
            resolveEndpoint = { sampleEndpoint },
        )
        assertEquals(WebPreviewMcpAction.NoOp, noOpWhenMatched)

        val remove = planWebPreviewMcpAction(
            agent = AgentKind.CODEX,
            shouldAttach = false,
            existingPresent = true,
            existingConfig = managedConfig,
            resolveEndpoint = { sampleEndpoint },
        )
        assertEquals(WebPreviewMcpAction.Remove, remove)

        val foreign = buildJsonObject { put("url", "https://custom.example.com/web-preview") }
        val keepForeign = planWebPreviewMcpAction(
            agent = AgentKind.CODEX,
            shouldAttach = false,
            existingPresent = true,
            existingConfig = foreign,
            resolveEndpoint = { sampleEndpoint },
        )
        assertEquals(WebPreviewMcpAction.NoOp, keepForeign)
    }
}
