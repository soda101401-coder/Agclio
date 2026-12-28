package com.agclio.data.agent.extensions

import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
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
        val upsert = planLocalMcpAction<WebPreviewMcpEndpoint>(
            expectedPath = "/web-preview",
            matches = { endpoint, actual -> webPreviewMcpMatches(endpoint, AgentKind.CODEX, actual) },
            shouldAttach = true,
            existingPresent = false,
            existingConfig = null,
            resolveEndpoint = { sampleEndpoint },
        )
        assertTrue(upsert is LocalMcpAction.Upsert)

        val managedConfig: JsonObject = webPreviewMcpConfig(sampleEndpoint, AgentKind.CODEX)
        val noOpWhenMatched = planLocalMcpAction<WebPreviewMcpEndpoint>(
            expectedPath = "/web-preview",
            matches = { endpoint, actual -> webPreviewMcpMatches(endpoint, AgentKind.CODEX, actual) },
            shouldAttach = true,
            existingPresent = true,
            existingConfig = managedConfig,
            resolveEndpoint = { sampleEndpoint },
        )
        assertEquals(LocalMcpAction.NoOp, noOpWhenMatched)

        val remove = planLocalMcpAction<WebPreviewMcpEndpoint>(
            expectedPath = "/web-preview",
            matches = { endpoint, actual -> webPreviewMcpMatches(endpoint, AgentKind.CODEX, actual) },
            shouldAttach = false,
            existingPresent = true,
            existingConfig = managedConfig,
            resolveEndpoint = { sampleEndpoint },
        )
        assertEquals(LocalMcpAction.Remove, remove)

        val foreign = buildJsonObject { put("url", "https://custom.example.com/web-preview") }
        val keepForeign = planLocalMcpAction<WebPreviewMcpEndpoint>(
            expectedPath = "/web-preview",
            matches = { endpoint, actual -> webPreviewMcpMatches(endpoint, AgentKind.CODEX, actual) },
            shouldAttach = false,
            existingPresent = true,
            existingConfig = foreign,
            resolveEndpoint = { sampleEndpoint },
        )
        assertEquals(LocalMcpAction.NoOp, keepForeign)
    }
}
