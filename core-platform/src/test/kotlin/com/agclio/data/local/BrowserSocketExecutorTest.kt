package com.agclio.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BrowserSocketExecutorTest {
    private fun command(id: Long, room: String, devPreview: RuntimeBridgeHooks.BrowserDevLease? = null) = BrowserSocketWire.Command(
        id, RuntimeBridgeHooks.BrowserSessionOwner("work", "codex", "runtime", room, "generation", "bridge"),
        "turn", "browser_tool", JSONObject().put("id", id), devPreview,
    )
    private fun receipt(value: Long) = JSONObject().put("content",
        JSONArray().put(JSONObject().put("type", "text").put("text", value.toString())))

    @Test fun sameOwnerSerializesDifferentOwnersProceedAndExactCancelDoesNotPoisonOthers() = runBlocking {
        val started = Channel<Long>(8)
        val completed = Channel<BrowserSocketExecutor.Completion>(8)
        val releaseA = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        val releaseA2 = CompletableDeferred<Unit>()
        val executor = BrowserSocketExecutor(this, { _, _, _, args, _ ->
            val id = args.getLong("id")
            started.send(id)
            when (id) {
                1L -> releaseA.await()
                2L -> releaseA2.await()
                3L -> releaseB.await()
            }
            receipt(id)
        }) { completed.trySend(it) }

        executor.start(command(1, "A"))
        executor.start(command(2, "A"))
        executor.start(command(3, "B"))
        // A2 must not run while A1 is holding its renderer. B is independent.
        assertEquals(setOf(1L, 3L), setOf(
            withTimeout(1_000) { started.receive() }, withTimeout(1_000) { started.receive() }))
        assertTrue(started.tryReceive().isFailure)

        executor.cancel(1)
        val canceled = withTimeout(1_000) { completed.receive() }
        assertEquals(1L, canceled.command.id)
        assertNull(canceled.result)
        executor.settle(canceled.command.id)
        assertEquals(2L, withTimeout(1_000) { started.receive() })

        releaseB.complete(Unit)
        val b = withTimeout(1_000) { completed.receive() }
        assertEquals(3L, b.command.id)
        assertNotNull(b.result)
        executor.settle(b.command.id)
        releaseA2.complete(Unit)
        val a2 = withTimeout(1_000) { completed.receive() }
        assertEquals(2L, a2.command.id)
        assertNotNull(a2.result)
        executor.settle(a2.command.id)
        executor.cancelAll()
    }

    @Test fun disconnectCancelsEveryNativeOwnerWithoutRestarting() = runBlocking {
        val started = Channel<Long>(4)
        val completed = Channel<BrowserSocketExecutor.Completion>(4)
        val never = CompletableDeferred<Unit>()
        val executor = BrowserSocketExecutor(this, { _, _, _, args, _ ->
            started.send(args.getLong("id"))
            never.await()
            receipt(args.getLong("id"))
        }) { completed.trySend(it) }
        executor.start(command(1, "A"))
        executor.start(command(2, "B"))
        assertEquals(setOf(1L, 2L), setOf(
            withTimeout(1_000) { started.receive() }, withTimeout(1_000) { started.receive() }))
        executor.cancelAll()
        val results = List(2) { withTimeout(1_000) { completed.receive() } }
        assertEquals(setOf(1L, 2L), results.map { it.command.id }.toSet())
        assertTrue(results.all { it.result == null })
        results.forEach { executor.settle(it.command.id) }
        assertTrue(started.tryReceive().isFailure)
    }
    @Test fun actualDevLeaseAndOrdinaryBrowserAreIndependentButDevRevisionsSerialize() = runBlocking {
        val started = Channel<Pair<Long, RuntimeBridgeHooks.BrowserDevLease?>>(8)
        val completed = Channel<BrowserSocketExecutor.Completion>(8)
        val waiting = CompletableDeferred<Unit>()
        val dev1 = RuntimeBridgeHooks.BrowserDevLease("preview-a", 1)
        val dev2 = RuntimeBridgeHooks.BrowserDevLease("preview-a", 2)
        val executor = BrowserSocketExecutor(this, { owner, _, _, args, lease ->
            assertEquals("room", owner.conversationId)
            val id = args.getLong("id")
            started.send(id to lease)
            if (id == 1L) waiting.await()
            receipt(id)
        }) { completed.trySend(it) }
        executor.start(command(1, "room", dev1))
        executor.start(command(2, "room", dev2))
        executor.start(command(3, "room"))
        assertEquals(setOf(1L to dev1, 3L to null), setOf(
            withTimeout(1_000) { started.receive() }, withTimeout(1_000) { started.receive() }))
        assertTrue(started.tryReceive().isFailure)
        val browser = withTimeout(1_000) { completed.receive() }
        assertEquals(3L, browser.command.id)
        executor.settle(browser.command.id)
        executor.cancel(1)
        val canceled = withTimeout(1_000) { completed.receive() }
        assertEquals(1L, canceled.command.id)
        assertNull(canceled.result)
        executor.settle(canceled.command.id)
        assertEquals(2L to dev2, withTimeout(1_000) { started.receive() })
        val newer = withTimeout(1_000) { completed.receive() }
        assertEquals(2L, newer.command.id)
        assertNotNull(newer.result)
        executor.settle(newer.command.id)
        executor.cancelAll()
    }

}
