package com.agclio.data.webpreview

import com.agclio.data.local.RuntimeBridgeHooks.BrowserDevLease
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveDevelopmentPreviewRegistryTest {
    private val owner = BrowserSessionOwner("profile", "codex", "runtime", "thread", "native-g1", "bridge-g1")
    private val target = DesignTarget(SessionKey("shared:profile", ProviderId.CODEX, "thread"), "runtime", "/work", 1)
    private val lease = BrowserDevLease("actual-rust-preview-id", 9)
    private fun bind(session: WebPreviewSession, host: TestHost): LiveDevelopmentPreviewRegistry.Binding =
        LiveDevelopmentPreviewRegistry.Binding(target, owner.bridgeGeneration,
            AgclioV2ServicesClient.WebPreviewReceipt(lease.id, lease.revision, true),
            session, host, { true }, { it.startsWith("http://localhost:5173/") })

    @Test fun nativeDevelopmentLeaseAndIndependentBrowserNeverStealEachOthersRenderer() = runBlocking {
        val browser = WebPreviewSession()
        val run = WebPreviewBridge
        val browserHost = TestHost("browser")
        val runHost = TestHost("run")
        val replacement = TestHost("replacement")
        browser.attachHost(browserHost)
        run.attachHost(runHost)
        val binding = bind(run, runHost)
        LiveDevelopmentPreviewRegistry.attach(binding)
        try {
            val args = JSONObject().put("expression", "document.title")
            val dev = WebPreviewMcp.callDevelopmentTool(owner, lease, "dev_web_preview_eval", args)
            assertFalse(dev.toString(), dev.optBoolean("isError"))
            assertEquals(1, runHost.evaluations)
            assertEquals(0, browserHost.evaluations)
            assertTrue(WebPreviewMcp.callDevelopmentTool(owner.copy(conversationId = "other"), lease, "dev_web_preview_eval", args).optBoolean("isError"))
            assertTrue(WebPreviewMcp.callDevelopmentTool(owner.copy(bridgeGeneration = "other"), lease, "dev_web_preview_eval", args).optBoolean("isError"))
            assertTrue(WebPreviewMcp.callDevelopmentTool(owner, lease.copy(revision = 8), "dev_web_preview_eval", args).optBoolean("isError"))
            assertTrue(WebPreviewMcp.callDevelopmentTool(owner, lease, "dev_web_preview_navigate",
                JSONObject().put("url", "https://other.example")).optBoolean("isError"))
            assertEquals(1, runHost.evaluations)
            // Even a switch after dispatch pins the actual renderer; no ensureHost fallback to new visible page.
            val pinnedFailure = runCatching {
                run.withPinnedHost(runHost, binding::isCurrent) {
                    run.attachHost(replacement)
                    run.evalExpr("document.title")
                }
            }
            assertTrue(pinnedFailure.isFailure)
            assertTrue(WebPreviewMcp.callDevelopmentTool(owner, lease, "dev_web_preview_eval", args).optBoolean("isError"))
            assertEquals(0, replacement.evaluations)
            val general = WebPreviewMcp.callSessionTool(browser, "web_preview_eval", args)
            assertFalse(general.optBoolean("isError"))
            assertEquals(1, browserHost.evaluations)
            assertEquals(0, replacement.evaluations)
        } finally {
            LiveDevelopmentPreviewRegistry.detach(binding)
            browser.detachHost(browserHost)
            run.detachHost(runHost)
            run.detachHost(replacement)
        }
    }

    @Test fun removingDevelopmentLeaseCancelsOnlyItsPendingHandoff() = runBlocking {
        val run = WebPreviewSession()
        val host = TestHost("run")
        run.attachHost(host)
        val binding = bind(run, host)
        LiveDevelopmentPreviewRegistry.attach(binding)
        try {
            val handoff = async(start = CoroutineStart.UNDISPATCHED) {
                WebPreviewMcp.callDevelopmentTool(owner, lease, "dev_web_preview_handoff", JSONObject().put("reason", "manual"))
            }
            kotlinx.coroutines.withTimeout(2_000) {
                run.state.first { it.handoff != null }
            }
            assertFalse(handoff.isCompleted)
            LiveDevelopmentPreviewRegistry.retireBridge("different-bridge")
            assertSame(binding, LiveDevelopmentPreviewRegistry.resolve(owner, lease))
            LiveDevelopmentPreviewRegistry.retireBridge(owner.bridgeGeneration)
            assertTrue(handoff.await().optBoolean("isError"))
            assertNull(LiveDevelopmentPreviewRegistry.resolve(owner, lease))
        } finally {
            LiveDevelopmentPreviewRegistry.detach(binding)
            run.detachHost(host)
        }
    }

    private class TestHost(val name: String) : WebPreviewHost {
        var evaluations: Int = 0
        override suspend fun navigate(url: String) = JSONObject().put("ok", true).put("url", url)
        override suspend fun reload() = JSONObject().put("ok", true)
        override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
        override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
        override suspend fun evaluateJson(script: String) = JSONObject().put("ok", true).put("value", name).also { evaluations++ }
    }
}
