package com.agclio.data.automation

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneControlOptimizationTest {
    @Test
    fun ordinaryTreeAndHybridProfileUseOnlyDescendantPrefetch() {
        val base = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID or
            AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE
        val ordinary = AndroidUiTreeRead()
        val hybrid = AndroidUiTreeRead("hybrid")
        for (count in listOf(1, 2, 10, AccessibilityNodeInfo.MAX_NUMBER_OF_PREFETCHED_NODES)) {
            assertEquals(base, ordinary.childPrefetch(0, count))
            assertEquals(base, hybrid.childPrefetch(0, count))
        }
        assertEquals("Snapshot id\n", ordinary.receipt("Snapshot id\n", "treeMs=10"))
        assertEquals("Snapshot id\nTreeProfile hybrid treeMs=10\n", hybrid.receipt("Snapshot id\n", "treeMs=10"))
        assertTrue(runCatching { AndroidUiTreeRead("unknown") }.isFailure)
    }

    @Test
    fun defaultCompactAndDiffStayOnTheServiceFastPath() {
        assertFalse(needsFullViews(JSONObject().put("since_snapshot", "s1")))
        val compact = JSONObject().put("compact", true)
        assertFalse(needsFullViews(compact))
        assertTrue(needsFullViews(JSONObject()))
        for ((key, value) in listOf("filter" to "name", "include_bounds" to true, "all_windows" to true,
            "tree_profile" to "hybrid", "tree_profile" to "siblings")) {
            assertTrue(needsFullViews(JSONObject().put("compact", true).put(key, value)))
        }
    }

    @Test
    fun finalVerificationSkipsTreeUnlessRequested() {
        val args = JSONObject()
        assertTrue(wantsActionTree(args))
        assertFalse(wantsActionTree(args.put("expected_text", "done")))
        assertTrue(wantsActionTree(args.put("since_snapshot", "s1")))
        assertFalse(wantsActionTree(args.put("include_final_screenshot", true)))
        assertTrue(wantsActionTree(args.put("include_final_snapshot", true)))
        assertFalse(wantsActionTree(args.put("include_final_snapshot", false)))
    }

    @Test
    fun expandedReadRestoresFlagsAfterSuccessAndFailure() {
        val keep = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        val all = keep or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        val writes = mutableListOf<Int>()
        assertEquals("tree", withExpandedFlags(keep, { writes.add(it) }) { "tree" })
        assertEquals(listOf(all, keep), writes)
        writes.clear()
        assertTrue(runCatching { withExpandedFlags(keep, { writes.add(it) }) { error("lost window") } }.isFailure)
        assertEquals(listOf(all, keep), writes)
        withExpandedFlags(all, { error("unnecessary update") }) { Unit }
        assertEquals(AndroidUiTreeRead.PREFETCH, AndroidUiTreeRead("important").childPrefetch(0, 2))
    }

    @Test
    fun siblingComparisonIsBoundedAndDoesNotAffectTheNextRead() {
        val limit = AccessibilityNodeInfo.MAX_NUMBER_OF_PREFETCHED_NODES
        val base = AndroidUiTreeRead.PREFETCH
        val grouped = base or AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS
        val comparison = AndroidUiTreeRead("siblings")
        assertEquals(base, comparison.childPrefetch(0, 1))
        assertEquals(grouped, comparison.childPrefetch(0, 2))
        assertEquals(grouped, comparison.childPrefetch(0, limit - 1))
        assertEquals(base, comparison.childPrefetch(1, limit - 1))
        assertEquals(base, comparison.childPrefetch(0, limit))
        assertEquals(base, AndroidUiTreeRead().childPrefetch(0, 2))
    }

    @Test
    fun compactFilterStillMatchesEveryFieldIgnoringCase() {
        val fields = listOf("Label", "Description", "Hint", "Resource")
        for (filter in fields + listOf(null)) {
            assertTrue(matchesUiFilter(filter?.uppercase(), fields[0], fields[1], fields[2], fields[3]))
        }
        assertFalse(matchesUiFilter("missing", fields[0], fields[1], fields[2], fields[3]))
    }

    @Test
    fun identicalRowsRemapDuplicatesInOrderWithFreshIds() {
        val label = "Repeated control with a long accessibility description"
        val old = UiSnapshot.capture("scope", mapOf("bg1e1" to label, "bg1e2" to label), false)
        val rows = mapOf("bg1e8" to label, "bg1e9" to label)
        val next = UiSnapshot.capture("scope", rows, false)
        assertEquals(
            "Snapshot ${next.token}\nDiff (old>new; use new ids only): bg1e1>bg1e8 bg1e2>bg1e9\n",
            next.render(rows, old, old.token),
        )
        assertFalse(next.hasId("bg1e1"))
        assertFalse(next.accepts(old.token, "scope"))
        assertEquals(next.render(rows, null, ""), next.render(rows, old, "stale"))
    }

    @Test
    fun sameSizeChangesMatchByContentAndReportReplacements() {
        val first = "First control with a long accessibility description"
        val second = "Second control with a long accessibility description"
        val old = UiSnapshot.capture("scope", mapOf("e1" to first, "e2" to second, "e3" to first), false)
        val rows = mapOf("e4" to second, "e5" to first, "e6" to "new")
        val next = UiSnapshot.capture("scope", rows, false)
        assertEquals(
            "Snapshot ${next.token}\nDiff (old>new; use new ids only): e2>e4 e1>e5\n- [e3]\n+ [e6] new\n",
            next.render(rows, old, old.token),
        )
    }

    @Test
    fun unchangedShortRowsStillPreferSmallerFullOutput() {
        val old = UiSnapshot.capture("scope", mapOf("e1" to "OK"), false)
        val rows = mapOf("e2" to "OK")
        val next = UiSnapshot.capture("scope", rows, false)
        assertEquals("Snapshot ${next.token}\n[e2] OK\n", next.render(rows, old, old.token))
    }

    @Test
    fun compactButtonNeedsOneUnambiguousLabel() {
        assertEquals("Search", soleLabel(" Search ", "Search"))
        assertEquals("搜索", soleLabel(null, " 搜索 "))
        assertEquals("Search", soleLabel("Search", null))
        assertEquals(null, soleLabel("Search", "Open filters"))
        assertEquals(null, soleLabel(" ", null))
    }

    @Test
    fun finalTextWaitCanFinishWithoutReadingAnotherTree() = runBlocking {
        val result = runGuiBatch(1, {}, {}, null)
        assertEquals(1, result.completed)
        assertEquals(null, result.stopped)
        assertEquals(null, result.readback)
    }

    @Test
    fun batchChecksEachBoundaryOnceAndVerifiesReadback() = runBlocking {
        val events = mutableListOf<String>()
        val result = runGuiBatch(2, { events.add("check") }, { events.add("step$it") }) {
            events.add("read")
            "snapshot"
        }
        assertEquals(listOf("check", "step0", "check", "step1", "check", "read", "check"), events)
        assertEquals("snapshot", result.readback)
    }

    @Test
    fun changedWindowStopsBeforeNextStepOrReadback() = runBlocking {
        var sent = 0
        val result = runGuiBatch(2, { if (sent > 0) throw GuiBatchStop("changed") }, { sent++ }) {
            error("readback on a different window")
        }
        assertEquals(1, sent)
        assertEquals(1, result.completed)
        assertEquals("changed", result.stopped)
    }


    @Test
    fun changeDuringLookupRechecksTextWithoutTreatingEventAsSuccess() = runBlocking {
        val signals = MutableStateFlow(0L)
        var reads = 0
        var checks = 0
        val matched = awaitGuiCondition(signals, 2000L, { checks++ }) {
            reads++
            if (reads < 3) signals.value++
            reads == 3
        }
        assertTrue(matched)
        assertEquals(3, reads)
        assertEquals(4, checks)
    }

    @Test
    fun silentWindowStillRechecksCondition() = runBlocking {
        var reads = 0
        assertTrue(awaitGuiCondition(MutableStateFlow(0L), 2000L, {}) { ++reads == 2 })
        assertEquals(2, reads)
    }

    @Test
    fun awaitUiIdleReturnsQuicklyWhenNoEventsArrive() = runBlocking {
        val signals = MutableStateFlow(0L)
        val start = System.currentTimeMillis()
        awaitUiIdle(signals = signals, quietMs = 80L, initialWaitMs = 80L, maxMs = 1_000L)
        val elapsed = System.currentTimeMillis() - start
        assertTrue("Expected fast idle return (< 250ms), got ${elapsed}ms", elapsed < 250L)
    }

    @Test
    fun awaitUiIdleWaitsForBurstThenSettlesAfterQuietWindow() = runBlocking {
        val signals = MutableStateFlow(0L)
        val producer = launch {
            delay(30L)
            signals.value = 1L
            delay(30L)
            signals.value = 2L
        }
        val start = System.currentTimeMillis()
        awaitUiIdle(signals = signals, quietMs = 80L, initialWaitMs = 120L, maxMs = 1_000L)
        producer.join()
        val elapsed = System.currentTimeMillis() - start
        assertTrue("Expected wait >= 120ms after burst, got ${elapsed}ms", elapsed >= 120L)
        assertTrue("Expected settle well before maxMs (< 450ms), got ${elapsed}ms", elapsed < 450L)
    }

    @Test
    fun awaitUiIdleCapsAtMaxMsUnderContinuousEvents() = runBlocking {
        val signals = MutableStateFlow(0L)
        val producer = launch {
            repeat(15) { i ->
                delay(25L)
                signals.value = (i + 1).toLong()
            }
        }
        val start = System.currentTimeMillis()
        awaitUiIdle(signals = signals, quietMs = 80L, initialWaitMs = 100L, maxMs = 180L)
        val elapsed = System.currentTimeMillis() - start
        producer.cancel()
        assertTrue("Expected cap near maxMs (< 350ms), got ${elapsed}ms", elapsed < 350L)
    }

    @Test
    fun sensitiveScreenshotReturnsStructuredTakeoverSignal() {
        val result = sensitiveScreenshotResult("Foreground: com.bank.app")
        assertFalse(result.optBoolean("isError"))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        val payload = JSONObject(text)
        assertTrue(payload.getBoolean("is_sensitive"))
        assertTrue(payload.getBoolean("requires_human_takeover"))
        assertEquals("secure_window", payload.getString("reason"))
        assertEquals("Foreground: com.bank.app", payload.getString("foreground"))
    }

    @Test
    fun toolCatalogReflectsOptimizedDefaultsAndBatchKeySupport() {
        assertEquals(720, DEFAULT_SCREENSHOT_MAX_WIDTH)
        assertEquals(60, DEFAULT_SCREENSHOT_QUALITY)

        val tools = AutomationTools.tools()
        val byName = (0 until tools.length()).associate { i ->
            val obj = tools.getJSONObject(i)
            obj.getString("name") to obj
        }

        val screenshot = byName.getValue("android_screenshot")
        assertTrue(screenshot.getString("description").contains("is_sensitive"))
        val shotProps = screenshot.getJSONObject("inputSchema").getJSONObject("properties")
        assertTrue(shotProps.getJSONObject("max_width").getString("description").contains("720"))
        assertTrue(shotProps.getJSONObject("quality").getString("description").contains("60"))

        val tap = byName.getValue("android_tap")
        val tapSnapDesc = tap.getJSONObject("inputSchema").getJSONObject("properties")
            .getJSONObject("include_final_snapshot").getString("description")
        assertTrue(tapSnapDesc.contains("Default true"))
        assertTrue(tapSnapDesc.contains("expected_text"))

        val batch = byName.getValue("android_batch")
        val batchProps = batch.getJSONObject("inputSchema").getJSONObject("properties")
        assertTrue(batchProps.getJSONObject("include_final_snapshot").getString("description").contains("Default true"))
        val fields = batchProps.getJSONObject("steps").getJSONObject("items").getJSONObject("properties")
        val args = fields.getJSONObject("args").getJSONObject("properties")
        for (option in listOf("append", "submit")) {
            assertEquals("boolean", args.getJSONObject(option).getString("type"))
        }
        val stepEnum = fields.getJSONObject("tool").getJSONArray("enum")
        val allowed = (0 until stepEnum.length()).map { stepEnum.getString(it) }
        assertTrue("android_press_key" in allowed)
    }

    @Test
    fun shortCircuitTreeReadRequiresUnchangedEventsAndMatchingNonTruncatedSnapshot() {
        val scope = UiSnapshot.scope(7, "com.example.app", null, 120, false)
        val snap = UiSnapshot.capture(scope, mapOf("e1" to "Button"), truncated = false)
        assertTrue(canShortCircuitTreeRead(snap.token, "", true, false, snap, scope, 3L, 3L, 10L, 10L, 1))
        assertFalse(canShortCircuitTreeRead(snap.token, "hybrid", true, false, snap, scope, 3L, 3L, 10L, 10L, 1))
        assertFalse(canShortCircuitTreeRead(snap.token, "", true, false, snap, scope, 3L, 4L, 10L, 10L, 1))
        assertFalse(canShortCircuitTreeRead(snap.token, "", true, false, snap, scope, 3L, 3L, 10L, 11L, 1))
        assertFalse(canShortCircuitTreeRead(snap.token, "", true, false, snap, "other", 3L, 3L, 10L, 10L, 1))
        assertFalse(canShortCircuitTreeRead("", "", true, false, snap, scope, 3L, 3L, 10L, 10L, 1))
        assertFalse(canShortCircuitTreeRead(snap.token, "", true, false, snap, scope, 3L, 3L, 10L, 10L, 0))
        val truncated = UiSnapshot.capture(scope, mapOf("e2" to "Button"), truncated = true)
        assertFalse(canShortCircuitTreeRead(truncated.token, "", true, false, truncated, scope, 3L, 3L, 10L, 10L, 1))
    }

    @Test
    fun touchDispatchReceiptDistinguishesFallbackFromInvalidReceipt() {
        assertFalse(com.agclio.data.adb.touchDispatchReceipt(0))
        assertTrue(com.agclio.data.adb.touchDispatchReceipt(1))
        assertTrue(runCatching { com.agclio.data.adb.touchDispatchReceipt(null) }.isFailure)
        assertTrue(runCatching { com.agclio.data.adb.touchDispatchReceipt(2) }.isFailure)
    }

    @Test
    fun filterTextFastPathOnlyTriggersOnCompactSingleWindowWithoutBenchmarkProfile() {
        assertTrue(canUseFilterTextFastPath("发布", "", true, false))
        assertFalse(canUseFilterTextFastPath(null, "", true, false))
        assertFalse(canUseFilterTextFastPath("   ", "", true, false))
        assertFalse(canUseFilterTextFastPath("发布", "hybrid", true, false))
        assertFalse(canUseFilterTextFastPath("发布", "", false, false))
        assertFalse(canUseFilterTextFastPath("发布", "", true, true))
    }

    @Test
    fun scrollSwipeDurationDefaultsFastAndClampsBounds() {
        assertEquals(DEFAULT_SCROLL_SWIPE_DURATION_MS, scrollSwipeDurationMs(JSONObject()))
        assertEquals(80L, scrollSwipeDurationMs(JSONObject().put("duration_ms", 10)))
        assertEquals(180L, scrollSwipeDurationMs(JSONObject().put("duration_ms", 180)))
        assertEquals(2_000L, scrollSwipeDurationMs(JSONObject().put("duration_ms", 9_999)))
    }
}
