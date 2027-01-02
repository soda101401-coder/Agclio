package com.agclio.data.local

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeBridgeOwnerExitTest {
    private fun owner(phase: RuntimeSharedBridgePhase = RuntimeSharedBridgePhase.RUNNING,
        generation: String = "service", request: String? = "owner", bridge: String? = "bridge") =
        RuntimeSharedBridgeConnection(generation, request, phase, null, null, bridge, null, emptyList())

    @Test fun disconnectAndSameOwnerNonterminalStatesDoNotFinishWithoutReceipt() = runTest {
        val expected = owner()
        val observed = MutableStateFlow<RuntimeSharedBridgeConnection?>(expected)
        val detached = MutableStateFlow(false)
        val wait = async { awaitSharedBridgeExit(expected, observed, detached) }
        runCurrent()
        assertEquals(1, observed.subscriptionCount.value)
        assertEquals(1, detached.subscriptionCount.value)
        for (state in listOf(null, owner(RuntimeSharedBridgePhase.STARTING), owner(),
            owner(RuntimeSharedBridgePhase.STOPPING), owner(bridge = "other-bridge"))) {
            observed.value = state
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertFalse(wait.isCompleted)
            assertFalse(observedBridgeOwnerExit(expected, state))
            assertEquals(1, observed.subscriptionCount.value)
        }
        observed.value = owner(RuntimeSharedBridgePhase.IDLE)
        runCurrent()
        assertTrue(wait.isCompleted)
        assertTrue(observedBridgeOwnerExit(expected, observed.value))
        assertEquals(0, observed.subscriptionCount.value)
        assertEquals(0, detached.subscriptionCount.value)
    }

    @Test fun actualTerminalAndReplacementOwnerCompleteEvenIfAlreadyPublished() = runTest {
        val expected = owner()
        for (event in listOf(owner(RuntimeSharedBridgePhase.IDLE), owner(RuntimeSharedBridgePhase.FAILED),
            owner(generation = "new-service"), owner(request = "new-owner"))) {
            assertTrue(observedBridgeOwnerExit(expected, event))
            val observed = MutableStateFlow<RuntimeSharedBridgeConnection?>(event)
            val detached = MutableStateFlow(false)
            val wait = async { awaitSharedBridgeExit(expected, observed, detached) }
            runCurrent()
            assertTrue(wait.isCompleted)
            assertEquals(0, observed.subscriptionCount.value)
            assertEquals(0, detached.subscriptionCount.value)
        }
    }

    @Test fun detachEndsListenerWithoutCreatingAnExitAndCancellationReleasesSubscriptions() = runTest {
        val expected = owner()
        val observed = MutableStateFlow<RuntimeSharedBridgeConnection?>(null)
        val detached = MutableStateFlow(false)
        val wait = async { awaitSharedBridgeExit(expected, observed, detached) }
        runCurrent()
        detached.value = true
        runCurrent()
        assertTrue(wait.isCompleted)
        assertFalse(observedBridgeOwnerExit(expected, observed.value))
        assertEquals(0, observed.subscriptionCount.value)
        assertEquals(0, detached.subscriptionCount.value)

        detached.value = false
        observed.value = expected
        val second = async { awaitSharedBridgeExit(expected, observed, detached) }
        runCurrent()
        assertEquals(1, observed.subscriptionCount.value)
        second.cancelAndJoin()
        assertEquals(0, observed.subscriptionCount.value)
        assertEquals(0, detached.subscriptionCount.value)
        assertFalse(observedBridgeOwnerExit(expected, observed.value))
    }
}
