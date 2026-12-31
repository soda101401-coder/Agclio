package com.agclio.data.agent.extensions

import com.agclio.domain.model.McpServerSpec
import com.agclio.domain.model.McpServerState
import com.agclio.domain.model.McpToolInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AgyBuiltinMcpLiveTest {
    private val name = "web_preview_mcp"
    private val url = "http://127.0.0.1:8769/web-preview"
    private val ready = McpServerState(name, McpServerSpec(name, serverUrl = url),
        status = "MCP_SERVER_STATUS_READY", tools = listOf(McpToolInfo("web_preview_navigate")))

    @Test fun sameAddressWithEmptyOrFailedToolCatalogGetsRealRefresh() = runBlocking {
        for (first in listOf(ready.copy(tools = emptyList()),
            ready.copy(status = "MCP_SERVER_STATUS_ERROR"))) {
            var reads = 0
            val refreshes = mutableListOf<String>()
            assertTrue(confirmAgyBuiltinMcpTools(setOf(name), url, { true },
                { listOf(if (++reads == 1) first else ready) }, { refreshes += it }))
            assertEquals(listOf(name), refreshes)
            assertEquals(2, reads)
        }
    }

    @Test fun disabledServerAndJustRefreshedWriteDoNotTriggerAnotherRefresh() = runBlocking {
        for (first in listOf(ready.copy(isEnabled = false),
            ready.copy(status = "MCP_SERVER_STATUS_DISABLED_BY_ADMIN"))) {
            assertFalse(confirmAgyBuiltinMcpTools(setOf(name), url, { true },
                { listOf(first) }, { fail("Disabled server must not refresh") }))
        }
        var reads = 0
        assertFalse(confirmAgyBuiltinMcpTools(setOf(name), url, { true },
            { ++reads; listOf(ready.copy(tools = emptyList())) }, refresh = null))
        assertEquals(1, reads)
    }

    @Test fun canonicalColdBrowserOnlyRotatesExactSameDeviceLoopbackTransport() {
        fun row(url: String, id: String = "device-id") = buildJsonObject {
            put("serverUrl", url)
            putJsonObject("headers") { put("X-Device-Id", id) }
        }
        val desired = row(url)
        val stale = row("http://127.0.0.1:8770/web-preview")
        assertTrue(canRotateCanonicalBrowser(stale, desired))
        assertFalse(canRotateCanonicalBrowser(desired, desired))
        assertFalse(canRotateCanonicalBrowser(row("http://127.0.0.1:8770/web-preview", "other-device"), desired))
        assertFalse(canRotateCanonicalBrowser(row("https://example.com/web-preview"), desired))
        assertFalse(canRotateCanonicalBrowser(row("http://127.0.0.1:8770/web-preview?extra=1"), desired))
        assertFalse(canRotateCanonicalBrowser(JsonObject(stale + ("disabled" to JsonPrimitive(true))), desired))
    }
}
