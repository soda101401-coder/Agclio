package com.agclio.data.automation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AccessibilityServiceStatusTest {
    @Test fun settingsGrantWithoutRealServiceConnectionIsNotSuccess() = runBlocking {
        val running = MutableStateFlow(false)
        val result = awaitAccessibilityConnection(running, { true }, timeoutMs = 20)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("尚未运行"))
        val denied = awaitAccessibilityConnection(running, { false }, timeoutMs = 20)
        assertTrue(denied.isFailure)
        assertTrue(denied.exceptionOrNull()?.message.orEmpty().contains("未接受"))
    }

    @Test fun connectedCallbackCompletesWaitAndDisconnectionIsObserved() = runBlocking {
        val running = MutableStateFlow(false)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { awaitAccessibilityConnection(running, { true }, timeoutMs = 1_000) }
        assertFalse(waiting.isCompleted)
        running.value = true
        assertTrue(waiting.await().isSuccess)
        assertTrue(awaitAccessibilityConnection(running, { true }, timeoutMs = 20).isSuccess)
        running.value = false
        assertTrue(awaitAccessibilityConnection(running, { true }, timeoutMs = 20).isFailure)
    }

    @Test fun settingsEventsRefreshWhileVisibleAndRestartReadsCurrentGrant() = runBlocking {
        var enabled = false
        var callback: (() -> Unit)? = null
        var registered = 0
        var unregistered = 0
        val subscribed = CompletableDeferred<Unit>()
        val observed = observeAccessibilityGrant({ enabled }) { changed ->
            callback = changed
            registered++
            subscribed.complete(Unit)
            AutoCloseable {
                callback = null
                unregistered++
            }
        }
        val firstCollector = async { observed.take(2).toList() }
        withTimeout(1_000) { subscribed.await() }
        // Receive the initial snapshot before switching the setting, as the UI does.
        kotlinx.coroutines.yield()
        enabled = true
        checkNotNull(callback).invoke()
        assertEquals(listOf(false, true), withTimeout(1_000) { firstCollector.await() })
        assertEquals(1, registered)
        assertEquals(1, unregistered)
        assertNull(callback)
        enabled = false // system changes during a stopped Settings screen
        assertFalse(withTimeout(1_000) { observed.first() })
        assertEquals(2, registered)
        assertEquals(2, unregistered)
    }
}
