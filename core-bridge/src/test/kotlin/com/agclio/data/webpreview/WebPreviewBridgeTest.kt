package com.agclio.data.webpreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPreviewBridgeTest {

    @Test
    fun extractDevUrls_stripsAnsiAndNormalizesLoopbackHosts() {
        val transcript = """
            \u001B[32m  VITE v6.1.0\u001B[0m  ready in 320 ms
              ➜  Local:   http://localhost:5173/
              ➜  Network: http://0.0.0.0:5173/
              ➜  API:     http://127.0.0.1:3000/api
              ➜  IPv6:    http://[::1]:8080/app
              ➜  Ignore:  http://localhost:80/
        """.trimIndent()

        val urls = WebPreviewBridge.extractDevUrls(transcript)
        assertEquals(
            listOf(
                "http://localhost:5173/",
                "http://127.0.0.1:3000/api",
                "http://localhost:8080/app",
            ),
            urls
        )
    }

    @Test
    fun normalizeUrl_handlesPortShorthandAndZeroHost() {
        assertEquals("http://localhost:5173", WebPreviewBridge.normalizeUrl("5173"))
        assertEquals("http://localhost:3000/login", WebPreviewBridge.normalizeUrl(":3000/login"))
        assertEquals("http://localhost:8080", WebPreviewBridge.normalizeUrl("http://0.0.0.0:8080"))
        assertEquals("http://localhost:4173", WebPreviewBridge.normalizeUrl("localhost:4173"))
        assertEquals("https://example.com", WebPreviewBridge.normalizeUrl("https://example.com"))
        assertEquals("", WebPreviewBridge.normalizeUrl("   "))
    }

    @Test
    fun allowedOriginRulesFor_usesExactSchemeHostPortWithoutWildcardPorts() {
        assertEquals(
            setOf("http://localhost:5173", "http://127.0.0.1:5173"),
            WebPreviewBridge.allowedOriginRulesFor("http://localhost:5173/dashboard?tab=1")
        )
        assertEquals(
            setOf("http://localhost:3000", "http://127.0.0.1:3000"),
            WebPreviewBridge.allowedOriginRulesFor("http://127.0.0.1:3000")
        )
        assertEquals(
            setOf("https://preview.example.com"),
            WebPreviewBridge.allowedOriginRulesFor("https://preview.example.com/path")
        )
        for (nonWeb in listOf("file:///etc/hosts", "file:/tmp/example", "ftp://example.com/page", "data:text/plain,preview")) {
            assertEquals("", WebPreviewBridge.normalizeUrl(nonWeb))
            assertTrue(WebPreviewBridge.allowedOriginRulesFor(nonWeb).isEmpty())
        }
        assertEquals(setOf("http://dev.example:5173"), WebPreviewBridge.allowedOriginRulesFor("dev.example:5173/path"))
        assertFalse(
            WebPreviewBridge.allowedOriginRulesFor("http://localhost:5173").any { it.contains(":*") }
        )
    }

    @Test
    fun pickedElementInfo_formatsMultiFrameworkAnnotationsAndIntent() {
        val a = PickedElementInfo(
            url = "http://localhost:5173/",
            tag = "button",
            selector = "#submit-btn",
            text = "Save changes",
            rectSummary = "120×40 @ (24, 300)",
            stylesSummary = "display: flex; fontSize: 14px",
            framework = "react",
            component = "SaveButton",
            source = "src/components/SaveButton.tsx:42",
            note = "Tighten vertical padding",
            intent = "Spacing",
        )
        val b = PickedElementInfo(
            url = "http://localhost:5173/",
            tag = "h1",
            selector = "header > h1",
            text = "Dashboard",
            rectSummary = "200×32 @ (16, 20)",
            stylesSummary = "",
            framework = "svelte",
            component = "Header",
            source = "src/Header.svelte:8:3",
        )
        val single = a.toChatPrompt()
        assertTrue(single.contains("`#submit-btn` (`<button>`) [Spacing]"))
        assertTrue(single.contains("Note: \"Tighten vertical padding\""))
        assertTrue(single.contains("in `SaveButton` (at `src/components/SaveButton.tsx:42`)"))

        val batch = WebPreviewBridge.formatPickedListForChat(listOf(a, b))
        assertTrue(batch.contains("Web Preview selected elements (2):"))
        assertTrue(batch.contains("#1 Selector: `#submit-btn`"))
        assertTrue(batch.contains("#2 Selector: `header > h1`"))
        assertTrue(batch.contains("[svelte]"))
    }

    @Test
    fun computeSnapshotDelta_returnsCompactAddedRemovedCounts() {
        val prev = listOf(
            "@e1 [link] \"Home\"",
            "@e2 [button] \"Save\"",
        )
        val curr = listOf(
            "@e1 [link] \"Home\"",
            "@e2 [button] \"Save\" disabled",
            "@e3 [status] \"Saved!\"",
        )
        val delta = WebPreviewBridge.computeSnapshotDelta(prev, curr)
        assertEquals(2, delta.added)
        assertEquals(1, delta.removed)
        assertEquals(1, delta.unchanged)
        assertTrue(delta.diffText.contains("- @e2 [button] \"Save\""))
        assertTrue(delta.diffText.contains("+ @e2 [button] \"Save\" disabled"))
        assertTrue(delta.diffText.contains("+ @e3 [status] \"Saved!\""))
    }

    @Test
    fun handleBridgeMessage_parsesViteOverlayAndHmrAutoClear() {
        WebPreviewBridge.handleBridgeMessage(
            """{"type":"viteOverlay","url":"http://localhost:5173/","plugin":"vite:esbuild","file":"src/App.tsx:12:4","message":"Expected ;"}"""
        )
        val ov = WebPreviewBridge.state.value.viteOverlay
        assertNotNull(ov)
        assertEquals("src/App.tsx:12:4", ov?.file)
        assertTrue(ov?.toChatPrompt().orEmpty().contains("Expected ;"))

        WebPreviewBridge.handleBridgeMessage("""{"type":"hmr","event":"updated","ts":123456}""")
        assertNull(WebPreviewBridge.state.value.viteOverlay)
        assertEquals("updated", WebPreviewBridge.state.value.hmrStatus)
        assertEquals(123456L, WebPreviewBridge.state.value.hmrPulseTs)
    }

    @Test
    fun handleBridgeMessage_supportsRetargetPreservingNoteAndRoutesAndAgentAction() {
        WebPreviewBridge.clearPins()
        WebPreviewBridge.updateState{it.copy(pickerActive=true)}
        WebPreviewBridge.handleBridgeMessage(
            """{"type":"picked","url":"http://localhost:5173/","tag":"svg","selector":"button > svg","text":"","ancestors":[{"selector":"button","tag":"button","label":"button"},{"selector":"button > svg","tag":"svg","label":"svg"}]}"""
        )
        WebPreviewBridge.updateLastPinAnnotation("Make icon slightly larger", "Spacing")
        assertEquals(1, WebPreviewBridge.state.value.pinnedElements.size)
        assertEquals(2, WebPreviewBridge.state.value.pinnedElements.last().ancestors.size)

        WebPreviewBridge.handleBridgeMessage(
            """{"type":"retarget","url":"http://localhost:5173/","tag":"button","selector":"button","text":"Submit","ancestors":[{"selector":"button","tag":"button","label":"button"}]}"""
        )
        assertEquals(1, WebPreviewBridge.state.value.pinnedElements.size)
        assertEquals("button", WebPreviewBridge.state.value.pinnedElements.last().selector)
        assertEquals("Make icon slightly larger", WebPreviewBridge.state.value.pinnedElements.last().note)
        assertEquals("Spacing", WebPreviewBridge.state.value.pinnedElements.last().intent)

        WebPreviewBridge.handleBridgeMessage("""{"type":"route","path":"/dashboard"}""")
        WebPreviewBridge.handleBridgeMessage("""{"type":"route","path":"/settings"}""")
        assertEquals("/settings", WebPreviewBridge.state.value.recentRoutes.first())

        WebPreviewBridge.handleBridgeMessage(
            """{"type":"agentAction","op":"click","ref":"@e3","label":"Save","rect":{"x":10,"y":20,"w":80,"h":36},"vw":390,"vh":844}"""
        )
        val act = WebPreviewBridge.state.value.agentAction
        assertNotNull(act)
        assertEquals("click", act?.op)
        assertEquals("@e3", act?.ref)
        WebPreviewBridge.clearAgentAction()
        assertNull(WebPreviewBridge.state.value.agentAction)
    }

    @Test
    fun backgroundHostProvider_autoAttachesAndRoutesMultiTabCommands() = runBlocking {
        val openedTabs = mutableListOf<String>()
        var selectedTab = ""
        var closedTab = ""
        val fakeHost = object : WebPreviewHost {
            override suspend fun navigate(url: String) = JSONObject().put("ok", true).put("url", url)
            override suspend fun reload() = JSONObject().put("ok", true)
            override suspend fun evaluateJson(script: String) = JSONObject().put("ok", true)
            override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
            override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
            override suspend fun listTabs() = JSONObject().put("ok", true).put("tabs", JSONArray())
            override suspend fun newTab(url: String?): JSONObject {
                openedTabs.add(url.orEmpty())
                return JSONObject().put("ok", true).put("tabId", "tab-${openedTabs.size}")
            }
            override suspend fun selectTab(tabId: String): JSONObject {
                selectedTab = tabId
                return JSONObject().put("ok", true).put("activeTabId", tabId)
            }
            override suspend fun closeTab(tabId: String): JSONObject {
                closedTab = tabId
                return JSONObject().put("ok", true).put("closedTabId", tabId)
            }
        }
        try {
            WebPreviewBridge.registerBackgroundHostProvider { fakeHost }
            val nav = WebPreviewBridge.navigate("https://example.com")
            assertTrue(nav.optBoolean("ok"))
            assertTrue(WebPreviewBridge.state.value.attached)
            assertTrue(WebPreviewBridge.state.value.agentDriving)

            val created = WebPreviewBridge.manageTabs("new", url = "5173")
            assertTrue(created.optBoolean("ok"))
            assertEquals(listOf("http://localhost:5173"), openedTabs)

            val switched = WebPreviewBridge.manageTabs("select", tabId = "tab-1")
            assertTrue(switched.optBoolean("ok"))
            assertEquals("tab-1", selectedTab)

            val closed = WebPreviewBridge.manageTabs("close", tabId = "tab-1")
            assertTrue(closed.optBoolean("ok"))
            assertEquals("tab-1", closedTab)
        } finally {
            WebPreviewBridge.registerBackgroundHostProvider(null)
            WebPreviewBridge.detachHost(fakeHost)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun navigate_autoSelectsDesktopForPublicWebAndAllowsExplicitOverride() = runBlocking {
        val applied = mutableListOf<Pair<WebPreviewViewport, Boolean>>()
        var renderedViewport = WebPreviewViewport.MOBILE
        var navigations = 0
        var failViewport = false
        val fakeHost = object : WebPreviewHost {
            override suspend fun navigate(url: String): JSONObject {
                navigations++
                return JSONObject().put("ok", true).put("url", url)
            }
            override suspend fun reload() = JSONObject().put("ok", true)
            override suspend fun evaluateJson(script: String) = JSONObject().put("ok", true)
            override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
            override suspend fun setViewport(viewport: WebPreviewViewport) = applyViewport(viewport, reload = true)
            override suspend fun applyViewport(viewport: WebPreviewViewport, reload: Boolean): JSONObject {
                applied.add(viewport to reload)
                if (failViewport) return JSONObject().put("ok", false).put("error", "Renderer not ready")
                renderedViewport = viewport
                return JSONObject().put("ok", true).put("viewport", viewport.name.lowercase())
            }
        }
        // The bridge retains the last viewport, but a newly attached renderer starts mobile.
        WebPreviewBridge.updateState { it.copy(viewport = WebPreviewViewport.DESKTOP) }
        WebPreviewBridge.attachHost(fakeHost)
        try {
            val webRes = WebPreviewBridge.navigate("https://example.com", includeSnapshot = false)
            assertEquals("desktop", webRes.optString("viewport"))
            assertEquals(WebPreviewViewport.DESKTOP, renderedViewport)
            assertEquals(listOf(WebPreviewViewport.DESKTOP to false), applied)

            val localRes = WebPreviewBridge.navigate("http://localhost:5173", includeSnapshot = false)
            assertEquals("mobile", localRes.optString("viewport"))
            assertEquals(WebPreviewViewport.MOBILE, renderedViewport)
            assertEquals(listOf(WebPreviewViewport.DESKTOP to false, WebPreviewViewport.MOBILE to false), applied)

            val pinnedRes = WebPreviewBridge.navigate("http://localhost:5173", includeSnapshot = false, viewport = "desktop")
            assertEquals("desktop", pinnedRes.optString("viewport"))
            assertEquals(WebPreviewViewport.DESKTOP, WebPreviewBridge.state.value.viewport)

            // Once explicitly pinned, subsequent navigations keep the chosen viewport until switched.
            val keptRes = WebPreviewBridge.navigate("http://localhost:3000", includeSnapshot = false)
            assertEquals("desktop", keptRes.optString("viewport"))
            assertEquals(WebPreviewViewport.DESKTOP, renderedViewport)
            assertEquals(listOf(WebPreviewViewport.DESKTOP to false, WebPreviewViewport.MOBILE to false,
                WebPreviewViewport.DESKTOP to false), applied)
            assertEquals(4, navigations)

            failViewport = true
            val failed = WebPreviewBridge.navigate("https://example.com", includeSnapshot = false, viewport = "tablet")
            assertFalse(failed.optBoolean("ok"))
            assertEquals("Renderer not ready", failed.optString("error"))
            assertEquals(4, navigations)
            assertEquals(WebPreviewViewport.DESKTOP, WebPreviewBridge.state.value.viewport)
        } finally {
            WebPreviewBridge.detachHost(fakeHost)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun requestHandoff_suspendsUntilCompleteHandoffAndHandlesTimeout() = runBlocking {
        val host = object : WebPreviewHost {
            override suspend fun navigate(url: String) = JSONObject()
            override suspend fun reload() = JSONObject()
            override suspend fun captureScreenshot(savePath: String?) = JSONObject()
            override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject()
            override suspend fun evaluateJson(script: String) = JSONObject()
        }
        WebPreviewBridge.attachHost(host)
        try {
            val job = async {
                WebPreviewBridge.requestHandoff(reason = "Complete 2FA login", timeoutMs = 5_000L)
            }
            delay(60)
            val pending = WebPreviewBridge.state.value.handoff
            assertNotNull(pending)
            assertEquals("Complete 2FA login", pending?.reason)
            assertTrue(WebPreviewBridge.state.value.agentPaused)
            assertTrue(WebPreviewBridge.state.value.takeoverSheetOpen)
            assertTrue(WebPreviewBridge.statusJson().optBoolean("handoffPending"))

            assertFalse(WebPreviewBridge.completeHandoff(resume = true, expectedId = "stale"))
            WebPreviewBridge.setAgentPaused(false)
            assertTrue(WebPreviewBridge.state.value.agentPaused)
            assertTrue(WebPreviewBridge.completeHandoff(resume = true, expectedId = pending!!.id))
            val result = job.await()
            assertTrue(result.optBoolean("ok"))
            assertEquals("completed", result.optString("status"))
            assertNull(WebPreviewBridge.state.value.handoff)
            assertFalse(WebPreviewBridge.state.value.agentPaused)

            val timedOut = WebPreviewBridge.requestHandoff(reason = "Timeout check", timeoutMs = 220L)
            assertFalse(timedOut.optBoolean("ok"))
            assertEquals("timed_out", timedOut.optString("status"))
            assertNull(WebPreviewBridge.state.value.handoff)

            assertTrue(WebPreviewBridge.state.value.agentPaused)
            assertFalse(timedOut.has("url"))
            WebPreviewBridge.setAgentPaused(false)

            val detached = async { WebPreviewBridge.requestHandoff("Detached host", 5_000L) }
            delay(60)
            WebPreviewBridge.detachHost(host)
            assertEquals("cancelled", detached.await().optString("status"))
        } finally {
            WebPreviewBridge.detachHost(host)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun explicitWaitReplacesDefaultSettleAndTimeoutHaltsBeforeNextClick() = runBlocking {
        var clicks = 0
        var idleChecks = 0
        var textChecks = 0
        val host = object : WebPreviewHost {
            override suspend fun navigate(url: String) = JSONObject()
            override suspend fun reload() = JSONObject()
            override suspend fun captureScreenshot(savePath: String?) = JSONObject()
            override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject()
            override suspend fun evaluateJson(script: String): JSONObject {
                val result = JSONObject().put("ok", true)
                when {
                    ".act(" in script -> clicks++
                    "wait_idle" in script -> {
                        idleChecks++
                        result.put("settled", true)
                    }
                    "wait_text" in script -> {
                        textChecks++
                        if (textChecks == 1) WebPreviewBridge.handleBridgeMessage("""{"type":"waitChanged"}""")
                        result.put("matched", textChecks >= 2)
                    }
                    "wait_selector" in script -> result.put("matched", false)
                    ".snapshot(" in script -> result.put("elements", "@e1 button")
                }
                return result
            }
        }
        try {
            WebPreviewBridge.registerBackgroundHostProvider { host }
            val click = WebPreviewActionStep("click", ref = "@e1")
            val result = WebPreviewBridge.actBatch(listOf(
                click,
                WebPreviewActionStep("wait_text", value = "Ready"),
                click.copy(settle = true),
                WebPreviewActionStep("wait_selector", value = "#missing", timeoutMs = 200),
                click,
            ))
            assertEquals(2, clicks)
            assertEquals(1, idleChecks)
            assertEquals(2, textChecks)
            assertFalse(result.getBoolean("ok"))
            assertEquals(3, result.getInt("completedSteps"))
            assertEquals(3, result.getInt("failedAtIndex"))
            val failed = result.getJSONArray("results").getJSONObject(3)
            assertTrue(failed.getBoolean("timedOut"))
            assertFalse(failed.getBoolean("matched"))
            assertNotNull(result.optJSONObject("snapshot"))
        } finally {
            WebPreviewBridge.registerBackgroundHostProvider(null)
            WebPreviewBridge.detachHost(host)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun navigateAndActBatch_attachSnapshotsAndStopOnFirstFailure() = runBlocking {
        var snapshotCalls = 0
        val executedOps = mutableListOf<String>()
        val fakeHost = object : WebPreviewHost {
            override suspend fun navigate(url: String) = JSONObject().put("ok", true).put("url", url)
            override suspend fun reload() = JSONObject().put("ok", true)
            override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
            override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
            override suspend fun evaluateJson(script: String): JSONObject {
                if (script.contains(".snapshot(")) {
                    snapshotCalls++
                    val lines = if (snapshotCalls == 1) {
                        "@e1 [textbox] \"Email\"\n@e2 [button] \"Sign in\""
                    } else {
                        "@e1 [textbox] \"Email\" value=\"a@b.com\"\n@e2 [button] \"Sign in\"\n@e3 [status] \"Signed in\""
                    }
                    return JSONObject().put("ok", true).put("elements", lines)
                }
                if (script.contains(".checkWait(")) {
                    return JSONObject().put("ok", true).put("settled", true)
                }
                if (script.contains(".act(")) {
                    executedOps.add(script)
                    if (script.contains("@e99")) {
                        return JSONObject().put("ok", false).put("error", "Element ref @e99 not found")
                    }
                    return JSONObject().put("ok", true)
                }
                return JSONObject().put("ok", true)
            }
        }
        try {
            WebPreviewBridge.registerBackgroundHostProvider { fakeHost }
            val nav = WebPreviewBridge.navigate("https://example.com", includeSnapshot = true)
            assertTrue(nav.optBoolean("ok"))
            val initialSnap = nav.optJSONObject("snapshot")
            assertNotNull(initialSnap)
            assertEquals("full", initialSnap?.optString("mode"))

            val batch = WebPreviewBridge.actBatch(
                steps = listOf(
                    WebPreviewActionStep(action = "type", ref = "@e1", value = "a@b.com", settle = false),
                    WebPreviewActionStep(action = "click", ref = "@e2", settle = true),
                ),
                includeSnapshot = true,
            )
            assertTrue(batch.optBoolean("ok"))
            assertEquals(2, batch.optInt("completedSteps"))
            assertEquals(2, executedOps.size)
            val deltaSnap = batch.optJSONObject("snapshot")
            assertNotNull(deltaSnap)
            assertEquals("delta", deltaSnap?.optString("mode"))
            assertTrue(deltaSnap?.optString("diff").orEmpty().contains("@e3"))

            val failingBatch = WebPreviewBridge.actBatch(
                steps = listOf(
                    WebPreviewActionStep(action = "click", ref = "@e99", settle = false),
                    WebPreviewActionStep(action = "click", ref = "@e2", settle = false),
                ),
                includeSnapshot = true,
            )
            assertFalse(failingBatch.optBoolean("ok"))
            assertEquals(0, failingBatch.optInt("completedSteps"))
            assertEquals(0, failingBatch.optInt("failedAtIndex"))
            assertNotNull(failingBatch.optJSONObject("snapshot"))
        } finally {
            WebPreviewBridge.registerBackgroundHostProvider(null)
            WebPreviewBridge.detachHost(fakeHost)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun failedNavigationAndTabSwitchNeverReturnOldSnapshotOrRunSecondAction() = runBlocking {
        var shots = 0
        var clicks = 0
        var navigations = 0
        val tab1 = WebPreviewTabSummary("tab-1", "https://a.example", "", false, true)
        val tab2 = WebPreviewTabSummary("tab-2", "https://b.example", "", false, true)
        val host = object : WebPreviewHost {
            override suspend fun navigate(url: String): JSONObject {
                navigations++
                return JSONObject().put("ok", false).put("loaded", false)
            }
            override suspend fun reload() = JSONObject()
            override suspend fun captureScreenshot(savePath: String?) = JSONObject()
            override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
            override suspend fun evaluateJson(script: String): JSONObject {
                if (".snapshot(" in script) {
                    shots++
                    return JSONObject().put("ok", true).put("elements", "@e1 button")
                }
                if (".act(" in script) {
                    clicks++
                    WebPreviewBridge.updateTabs(listOf(tab1.copy(active = false), tab2), tab2.id)
                }
                return JSONObject().put("ok", true)
            }
        }
        WebPreviewBridge.attachHost(host)
        try {
            WebPreviewBridge.updateTabs(listOf(tab1), tab1.id)
            val initial = WebPreviewBridge.snapshot(false, 80)
            assertEquals("full", initial.optString("mode"))
            val failed = WebPreviewBridge.navigate("https://failed.example")
            assertFalse(failed.optBoolean("ok"))
            assertFalse(failed.has("snapshot"))
            assertEquals(1, navigations)
            assertEquals(1, shots)
            val click = WebPreviewActionStep("click", ref = "@e1", settle = false)
            val batch = WebPreviewBridge.actBatch(listOf(click, click))
            assertFalse(batch.optBoolean("ok"))
            assertEquals(1, batch.optInt("completedSteps"))
            assertEquals(1, batch.optInt("failedAtIndex"))
            assertEquals(1, clicks)
            assertFalse(batch.has("snapshot"))
            val next = WebPreviewBridge.snapshot(false, 80, true)
            assertEquals("full", next.optString("mode"))
            assertEquals(2, shots)
        } finally {
            WebPreviewBridge.detachHost(host)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun batchSkipsIntermediateTypeSettleAndRoutesHistoryAndKeys() = runBlocking {
        var idleWaits = 0
        var backs = 0
        var forwards = 0
        val scripts = mutableListOf<String>()
        val host = object : WebPreviewHost {
            override suspend fun navigate(url: String) = JSONObject().put("ok", true)
            override suspend fun reload() = JSONObject().put("ok", true)
            override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
            override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
            override suspend fun goBack(): JSONObject { backs++; return JSONObject().put("ok", true).put("op", "back") }
            override suspend fun goForward(): JSONObject { forwards++; return JSONObject().put("ok", true).put("op", "forward") }
            override suspend fun evaluateJson(script: String): JSONObject {
                scripts.add(script)
                return when {
                    "wait_idle" in script -> { idleWaits++; JSONObject().put("ok", true).put("settled", true) }
                    ".snapshot(" in script -> JSONObject().put("ok", true).put("elements", "@e1 [textbox]")
                    else -> JSONObject().put("ok", true)
                }
            }
        }
        try {
            WebPreviewBridge.registerBackgroundHostProvider { host }
            val result = WebPreviewBridge.actBatch(listOf(
                WebPreviewActionStep("type", ref = "@e1", value = "alice"),
                WebPreviewActionStep("type", ref = "@e2", value = "secret", submit = true),
                WebPreviewActionStep("press_key", value = "Escape", settle = false),
                WebPreviewActionStep("back", settle = false),
                WebPreviewActionStep("forward", settle = false),
            ))
            assertTrue(result.getBoolean("ok"))
            assertEquals(5, result.getInt("completedSteps"))
            assertEquals(1, idleWaits)
            assertEquals(1, backs)
            assertEquals(1, forwards)
            assertTrue(scripts.any { "\"type\",\"@e2\",\"secret\",null,true" in it })
            assertTrue(scripts.any { "\"press_key\",null,\"Escape\"" in it })
        } finally {
            WebPreviewBridge.registerBackgroundHostProvider(null)
            WebPreviewBridge.detachHost(host)
            WebPreviewBridge.dismissLivePreview()
        }
    }

    @Test
    fun openTakeoverPausesAutomationAndRedactsThePageUntilExplicitResume() = runBlocking {
        val browser = TestHandoffHost()
        WebPreviewBridge.attachHost(browser)
        try {
            WebPreviewBridge.updateTabs(listOf(
                WebPreviewTabSummary("tab-1", "https://test.invalid/login?code=private", "Manual login", false, true),
            ), "tab-1")
            WebPreviewBridge.openTakeoverSheet(browser, "stale-tab")
            assertFalse(WebPreviewBridge.state.value.takeoverSheetOpen)
            assertFalse(WebPreviewBridge.state.value.agentPaused)
            WebPreviewBridge.openTakeoverSheet(browser, "tab-1")
            assertTrue(WebPreviewBridge.state.value.takeoverSheetOpen)
            assertTrue(WebPreviewBridge.state.value.agentPaused)
            assertFalse(WebPreviewBridge.statusJson().has("url"))
            assertFalse(WebPreviewBridge.statusJson().has("tabs"))
            assertFalse(WebPreviewBridge.snapshot(false, 80).optBoolean("ok"))
            for (tool in listOf("console", "network", "storage", "audit", "eval", "screenshot", "snapshot", "act", "navigate", "tabs", "handoff")) {
                val result = WebPreviewMcp.dispatchBrowserTool("web_preview_$tool", JSONObject())
                assertFalse(tool, result.optBoolean("ok", true))
            }
            assertTrue(WebPreviewMcp.dispatchBrowserTool("web_preview_status", JSONObject()).optBoolean("agentPaused"))
            assertEquals(0, browser.evaluations)

            WebPreviewBridge.closeTakeoverSheet()
            assertTrue(WebPreviewBridge.state.value.agentPaused)
            WebPreviewBridge.setAgentPaused(false)
            assertEquals("Manual login", WebPreviewBridge.statusJson().optString("title"))
            Unit
        } finally {
            WebPreviewBridge.detachHost(browser)
            WebPreviewBridge.setAgentPaused(false)
        }
    }

    @Test
    fun takeoverRevokesInFlightAgentCallsAndDoesNotReplayAfterResume() = runBlocking {
        val browser = TestHandoffHost()
        try {
            val coldOpen = WebPreviewBridge.whileAgentHasControl {
                WebPreviewBridge.attachHost(browser)
                JSONObject().put("ok", true)
            }
            assertTrue(coldOpen.optBoolean("ok"))
            val started = CompletableDeferred<Unit>()
            val response = CompletableDeferred<JSONObject>()
            val request = async {
                WebPreviewBridge.whileAgentHasControl {
                    started.complete(Unit)
                    response.await()
                }
            }
            started.await()
            WebPreviewBridge.openTakeoverSheet(browser, "")
            WebPreviewBridge.setAgentPaused(false)
            response.complete(JSONObject().put("ok", true).put("secret", "must-not-return"))
            assertFalse(request.await().has("secret"))
            assertFalse(request.await().optBoolean("ok"))
            Unit
        } finally {
            WebPreviewBridge.detachHost(browser)
            WebPreviewBridge.setAgentPaused(false)
        }
    }

    @Test
    fun onlyTheRendererReceivingHandoffMaySettleIt() = runBlocking {
        val developerPreview = TestHandoffHost()
        val backgroundBrowser = TestHandoffHost()
        WebPreviewBridge.attachHost(developerPreview)
        try {
            val request = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                WebPreviewBridge.requestHandoff("Manual login", 10_000L)
            }
            val handoff = checkNotNull(WebPreviewBridge.state.value.handoff)
            assertFalse(WebPreviewBridge.completeHandoff(true, handoff.id, backgroundBrowser))
            assertEquals(handoff, WebPreviewBridge.state.value.handoff)
            assertFalse(request.isCompleted)
            WebPreviewBridge.dismissLivePreview(backgroundBrowser)
            WebPreviewBridge.closeTakeoverSheet(backgroundBrowser)
            assertEquals(handoff, WebPreviewBridge.state.value.handoff)
            assertTrue(WebPreviewBridge.state.value.takeoverSheetOpen)
            assertTrue(WebPreviewBridge.completeHandoff(true, handoff.id, developerPreview))
            assertTrue(request.await().getBoolean("ok"))
            Unit
        } finally {
            WebPreviewBridge.detachHost(developerPreview)
        }
    }

    @Test
    fun browserSessionOperationsStayOnTheirOwnRendererWhenAnotherSessionAttaches() = runBlocking {
        val agentBrowser = WebPreviewSession()
        // This is still the actual Run developer preview compatibility entrypoint.
        val developerPreview = WebPreviewBridge
        val agentHost = TestHandoffHost()
        val devHost = TestHandoffHost()
        agentBrowser.attachHost(agentHost)
        try {
            agentBrowser.updateTabs(listOf(WebPreviewTabSummary("same-tab", "https://a.invalid", "A", false, true)), "same-tab")
            val agentRequest = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                agentBrowser.requestHandoff("Agent A", 10_000L)
            }
            val handoff = checkNotNull(agentBrowser.state.value.handoff)
            developerPreview.attachHost(devHost)
            developerPreview.updateTabs(listOf(WebPreviewTabSummary("same-tab", "http://localhost:1234", "B", false, true)), "same-tab")
            assertEquals(handoff, agentBrowser.state.value.handoff)
            assertFalse(agentRequest.isCompleted)
            assertTrue(agentBrowser.isActiveHost(agentHost))
            assertTrue(developerPreview.isActiveHost(devHost))
            assertEquals("B", WebPreviewMcp.dispatchBrowserTool("web_preview_status", JSONObject(), developerPreview).getString("title"))
            assertTrue(agentBrowser.completeHandoff(true, handoff.id, agentHost))
            assertTrue(agentRequest.await().getBoolean("ok"))
            assertEquals("A", WebPreviewMcp.dispatchBrowserTool("web_preview_status", JSONObject(), agentBrowser).getString("title"))
            assertTrue(WebPreviewMcp.dispatchBrowserTool("web_preview_eval", JSONObject().put("expression", "1"), agentBrowser).getBoolean("ok"))
            assertEquals(1, agentHost.evaluations)
            assertEquals(0, devHost.evaluations)
            developerPreview.detachHost(devHost)
            assertTrue(agentBrowser.isActiveHost(agentHost))
            Unit
        } finally {
            agentBrowser.detachHost(agentHost)
            developerPreview.detachHost(devHost)
        }
    }

    @Test
    fun onUserTurnStarted_autoDismissesAfterTwoIdleTurnsAndResetsOnActivity() = runBlocking {
        val session = WebPreviewSession()
        val host = TestHandoffHost()
        session.attachHost(host)
        try {
            session.updateTabs(listOf(WebPreviewTabSummary("tab-1", "https://deepseek.com", "DeepSeek", false, true)), "tab-1")
            assertTrue(session.navigate("https://deepseek.com", includeSnapshot = false).getBoolean("ok"))
            assertTrue(session.state.value.agentDriving)

            // Turn 2 without browser use keeps the preview open.
            assertFalse(session.onUserTurnStarted(host))
            assertTrue(session.state.value.agentDriving)

            // Browser activity resets the idle counter.
            assertTrue(session.navigate("https://deepseek.com/docs", includeSnapshot = false).getBoolean("ok"))
            assertFalse(session.onUserTurnStarted(host))
            assertTrue(session.state.value.agentDriving)

            // Active takeover sheet prevents auto-dismiss.
            session.openTakeoverSheet(host, "tab-1")
            assertFalse(session.onUserTurnStarted(host))
            assertTrue(session.state.value.agentDriving)
            session.closeTakeoverSheet(host)

            // Two consecutive idle turns dismiss the inline preview while keeping tabs intact.
            assertFalse(session.onUserTurnStarted(host))
            assertTrue(session.state.value.agentDriving)
            assertTrue(session.onUserTurnStarted(host))
            assertFalse(session.state.value.agentDriving)
            assertEquals(1, session.state.value.tabs.size)
            assertTrue(session.isActiveHost(host))
        } finally {
            session.detachHost(host)
        }
    }

    private class TestHandoffHost : WebPreviewHost {
        var evaluations = 0
        override suspend fun navigate(url: String) = JSONObject().put("ok", true)
        override suspend fun reload() = JSONObject().put("ok", true)
        override suspend fun evaluateJson(script: String): JSONObject {
            evaluations++
            return JSONObject().put("ok", true)
        }
        override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
        override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
    }
}
