package com.agclio.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DshRuntimeStartGateTest {
    @Test
    fun nativeStartAndStopSerializeWithoutAnIndependentStopFlag() = runBlocking {
        val gate = DshRuntimeStartGate()
        assertEquals("cold-start", gate.start { "cold-start" })
        gate.stop {}
        assertEquals("new-request", gate.start { "new-request" })
    }

    @Test
    fun queuedRequestChecksCurrentOwnerIntentAfterStop() = runBlocking {
        val gate = DshRuntimeStartGate()
        val releaseStop = CompletableDeferred<Unit>()
        var requested = true
        val stop = async(start = CoroutineStart.UNDISPATCHED) {
            gate.stop { requested = false; releaseStop.await() }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            gate.start(stillRequested = { requested }) { error("stale request must not launch") }
        }
        assertFalse(pending.isCompleted)
        releaseStop.complete(Unit)
        stop.await()
        assertNull(pending.await())
        requested = true
        assertEquals("manual-start", gate.start(stillRequested = { requested }) { "manual-start" })
    }

    @Test
    fun oneOwnerStopDoesNotRejectOtherRuntime() = runBlocking {
        val gate = DshRuntimeStartGate()
        var firstRequested = true
        gate.stop { firstRequested = false }
        assertNull(gate.start(stillRequested = { firstRequested }) { error("stopped owner") })
        assertEquals("other-runtime", gate.start(stillRequested = { true }) { "other-runtime" })
    }
}
