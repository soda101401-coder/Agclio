package com.agclio.data.webpreview

import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UserBrowserNavigationTest {
    private val owner = BrowserSessionOwner("p", "codex", "r", "thread", "native", "bridge")

    @Test fun newRendererActivatesWithoutAgentActivityAndUserCloseAllowsAgent() = runBlocking {
        val registry = OwnedWebPreviewRegistry({ _, _ -> Host() }, {})
        val entry = registry.resolveForUser(owner)!!
        assertTrue(entry.session.openInteractiveHost(entry.host) { true })
        assertTrue(entry.session.isActiveHost(entry.host))
        assertTrue(entry.session.state.value.takeoverSheetOpen)
        assertTrue(entry.session.state.value.agentPaused)
        assertTrue(entry.session.navigateByUser("example.com", entry.host).getBoolean("ok"))
        assertEquals("http://example.com", entry.host.visited)
        assertTrue(entry.session.navigateByUser("hello world", entry.host).getBoolean("ok"))
        assertEquals("https://www.google.com/search?q=hello+world", entry.host.visited)
        assertFalse(entry.session.navigateByUser("javascript:alert(1)", entry.host).getBoolean("ok"))
        entry.session.manageTabs("new", byUser = true)
        assertFalse(entry.session.state.value.agentDriving)
        assertEquals(0L, entry.session.state.value.lastAgentActivityTs)
        entry.session.closeTakeoverSheet(entry.host)
        assertFalse(entry.session.state.value.agentPaused)
        assertFalse(entry.session.navigateByUser("other.com", entry.host).getBoolean("ok"))
    }

    @Test fun userCannotReopenDifferentNativeOrBridgeGenerationAndRevokedHostCannotNavigate() = runBlocking {
        val registry = OwnedWebPreviewRegistry({ _, _ -> Host() }, {})
        val old = owner.copy(generation = "old")
        val latest = registry.resolve(owner)!!
        assertNull(registry.resolveForUser(old))
        assertNull(registry.resolveForUser(owner.copy(bridgeGeneration = "old-bridge")))
        assertSame(latest, registry.resolveForUser(owner))
        assertFalse(latest.session.openInteractiveHost(latest.host) { false })
        assertFalse(latest.session.state.value.takeoverSheetOpen)
        assertTrue(latest.session.openInteractiveHost(latest.host) { true })
        latest.session.detachHost(latest.host)
        assertFalse(latest.session.navigateByUser("example.com", latest.host).getBoolean("ok"))
        assertNull(latest.host.visited)
    }

    private class Host : WebPreviewHost {
        var visited: String? = null
        override suspend fun navigate(url: String) = JSONObject().put("ok", true).also { visited = url }
        override suspend fun newTab(url: String?) = JSONObject().put("ok", true)
        override suspend fun reload() = JSONObject().put("ok", true)
        override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
        override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
        override suspend fun evaluateJson(script: String) = JSONObject().put("ok", true)
    }
}
