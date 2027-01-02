package com.agclio.data.local

import com.agclio.data.automation.background.ExperimentalPhoneSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AndroidPhoneHostDispatchTest {
    private val scope = ExperimentalPhoneSession.Scope(7, 8L, 400, 800, "owner", "", true)
    private fun result(message: String, error: Boolean = false) = JSONObject().put("isError", error)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
    private fun message(result: JSONObject) = result.getJSONArray("content").getJSONObject(0).getString("text")

    @Test fun displayControlChecksOwnerBeforeRoutingAndAcceptsItsOwnModeChange() = runBlocking {
        var oldMode = true
        var owns = true
        var calls = 0
        suspend fun call(allowed: Boolean, loseOwner: Boolean = false) = executePhoneTool(
            requestMatches = { true }, tool = "android_display", experimental = false,
            ownerAdmitted = { owns }, admitted = { oldMode },
            currentDisplay = { error("no display required") }, unavailable = { error("no fallback") },
            readEpoch = { error("no UI read") }, bindDisplay = { error("command owns transition") },
            secondary = { error("no secondary dispatch") }, foreground = { error("no main dispatch") },
            displayAccess = { allowed }, displayCommand = {
                calls++
                oldMode = false
                if (loseOwner) owns = false
                result("started")
            },
        )
        assertTrue(call(false).getBoolean("isError"))
        assertEquals(0, calls)
        assertEquals("started", message(call(true)))
        assertEquals(1, calls)
        oldMode = true
        assertTrue(message(call(true, loseOwner = true)).contains("outcome unknown"))
        assertEquals(2, calls)
    }

    @Test fun mainOnlyToolsNeverBindOrDispatchOnSecondary() = runBlocking {
        for (name in listOf("app_functions_list", "app_functions_execute", "android_annotate")) {
            val reply = executePhoneTool(
                requestMatches = { true }, tool = name, experimental = true,
                ownerAdmitted = { true }, admitted = { true },
                currentDisplay = { scope }, unavailable = { error("display available") },
                readEpoch = { error("no main read") }, bindDisplay = { error("no binding") },
                secondary = { error("no secondary dispatch") }, foreground = { error("no fallback") },
            )
            assertTrue(reply.getBoolean("isError"))
            assertTrue(message(reply).contains("main display"))
        }
    }

    @Test fun unavailableSecondaryPreservesNativeFailureBeforeEpochOrBinding() = runBlocking {
        var admitted = true
        val reply = executePhoneTool(
            requestMatches = { true }, tool = "android_get_ui_tree", experimental = true,
            ownerAdmitted = { true }, admitted = { admitted },
            currentDisplay = { admitted = false; null },
            unavailable = { result("ApplicationSharedMemory not initialized", true) },
            readEpoch = { error("secondary must not read default-display epoch") },
            bindDisplay = { error("unavailable display must not bind turn") },
            secondary = { error("not dispatched") }, foreground = { error("no fallback") },
        )
        assertTrue(reply.getBoolean("isError"))
        assertEquals("ApplicationSharedMemory not initialized", message(reply))
    }

    @Test fun failedSecondaryDoesNotBindTurnAndExplicitOffUsesMainEvenBeforeCleanup() = runBlocking {
        val turns = com.agclio.data.automation.background.PhoneDisplayTurnBinding()
        val owner = com.agclio.data.automation.background.ExperimentalPhoneOwner(
            "p", "codex", "thread", "runtime", "native", "turn",
        )
        var generation = 1L
        var selectedSecondary = true
        var foregroundCalls = 0
        suspend fun call() = executePhoneTool(
            requestMatches = { true }, tool = "android_get_status", experimental = selectedSecondary,
            ownerAdmitted = { true }, admitted = { true },
            currentDisplay = { if (selectedSecondary) null else error("main selection must ignore secondary cleanup") },
            unavailable = { result("native display failed", true) },
            readEpoch = { error("status has no read epoch") },
            bindDisplay = { turns.bind(owner, generation) },
            secondary = { error("failed display must never dispatch") },
            foreground = { foregroundCalls++; result("main") },
        )
        assertTrue(call().getBoolean("isError"))
        assertEquals(0, foregroundCalls)
        // Explicit mode switch, not a fallback or a retry of a dispatched action.
        selectedSecondary = false
        generation++
        assertEquals("main", message(call()))
        assertEquals(1, foregroundCalls)
        // A turn that actually dispatched on main is bound; a subsequent mode
        // change cannot redirect an old action to another display.
        generation++
        assertTrue(call().getBoolean("isError"))
        assertEquals(1, foregroundCalls)
    }

    @Test fun secondaryUsesItsOwnDisplayNotForegroundEpoch() = runBlocking {
        var bound = false
        val reply = executePhoneTool(
            requestMatches = { true }, tool = "android_get_ui_tree", experimental = true,
            ownerAdmitted = { true }, admitted = { true },
            currentDisplay = { scope }, unavailable = { error("display available") },
            readEpoch = { error("no main-screen epoch") }, bindDisplay = { bound = true; true },
            secondary = { assertEquals(scope, it); assertTrue(bound); result("secondary") },
            foreground = { error("no fallback") },
        )
        assertEquals("secondary", message(reply))
    }

    @Test fun missingOwnerDoesNotExposeNativeDisplayError() = runBlocking {
        val reply = executePhoneTool(
            requestMatches = { true }, tool = "android_get_ui_tree", experimental = true,
            ownerAdmitted = { false }, admitted = { false },
            currentDisplay = { error("not admitted") }, unavailable = { error("not admitted") },
            readEpoch = { error("not admitted") }, bindDisplay = { error("not admitted") },
            secondary = { error("not admitted") }, foreground = { error("not admitted") },
        )
        assertTrue(message(reply).contains("No action was dispatched"))
    }

    @Test fun mainScreenStillRequiresAndFencesAutomaticReadEpoch() = runBlocking {
        var epoch: Long? = null
        var dispatched = false
        suspend fun call() = executePhoneTool(
            requestMatches = { true }, tool = "android_get_ui_tree", experimental = false,
            ownerAdmitted = { true }, admitted = { true },
            currentDisplay = { error("main-screen read") }, unavailable = { error("main-screen read") },
            readEpoch = { epoch }, bindDisplay = { true },
            secondary = { error("main-screen read") },
            foreground = { read -> dispatched = true; assertTrue(checkNotNull(read).invoke()); epoch = null
                assertFalse(read.invoke()); result("revoked", true) },
        )
        assertTrue(message(call()).contains("No action was dispatched"))
        assertFalse(dispatched)
        epoch = 1L
        assertEquals("revoked", message(call()))
        assertTrue(dispatched)
    }

    @Test fun interruptedDispatchDoesNotClaimItNeverRanOrReturnStaleData() = runBlocking {
        var owns = true
        val reply = executePhoneTool(
            requestMatches = { true }, tool = "android_get_status", experimental = true,
            ownerAdmitted = { owns }, admitted = { owns },
            currentDisplay = { scope }, unavailable = { error("display available") },
            readEpoch = { error("no read") }, bindDisplay = { true },
            secondary = { owns = false; result("stale payload") }, foreground = { error("no fallback") },
        )
        assertTrue(reply.getBoolean("isError"))
        assertTrue(message(reply).contains("outcome unknown"))
        assertFalse(message(reply).contains("stale payload"))
    }

    @Test fun cancelledDispatchPropagatesCancellation() = runBlocking {
        try {
            executePhoneTool(
                requestMatches = { true }, tool = "android_get_status", experimental = true,
                ownerAdmitted = { true }, admitted = { true }, currentDisplay = { scope },
                unavailable = { error("display available") }, readEpoch = { error("no read") },
                bindDisplay = { true }, secondary = { throw CancellationException("test") },
                foreground = { error("no fallback") },
            )
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
    }
}
