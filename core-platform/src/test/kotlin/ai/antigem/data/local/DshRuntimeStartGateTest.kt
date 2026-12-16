package ai.antigem.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshRuntimeStartGateTest {
    @Test
    fun automaticStartupAndRecoveryStayStoppedUntilAnExplicitStart() = runBlocking {
        val gate = DshRuntimeStartGate()
        assertEquals("cold-start", gate.start(userInitiated = false) { "cold-start" })
        gate.stop(userInitiated = true) {}
        assertTrue(gate.wasExplicitlyStopped)
        assertNull(gate.start(userInitiated = false) { error("automatic path must not launch") })
        assertEquals("manual-start", gate.start(userInitiated = true) { "manual-start" })
        assertFalse(gate.wasExplicitlyStopped)
        assertEquals("recovered", gate.start(userInitiated = false) { "recovered" })
    }

    @Test
    fun automaticRequestQueuedDuringStopDoesNotRelaunch() = runBlocking {
        val gate = DshRuntimeStartGate()
        val releaseStop = CompletableDeferred<Unit>()
        val stop = async(start = CoroutineStart.UNDISPATCHED) {
            gate.stop(userInitiated = true) { releaseStop.await() }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            gate.start(userInitiated = false) { "unexpected restart" }
        }
        assertFalse(pending.isCompleted)
        releaseStop.complete(Unit)
        stop.await()
        assertNull(pending.await())
    }

    @Test
    fun oldExplicitStartQueuedBehindStopIsRejectedWithoutClearingStop() = runBlocking {
        val gate = DshRuntimeStartGate()
        val releaseStop = CompletableDeferred<Unit>()
        val stop = async(start = CoroutineStart.UNDISPATCHED) {
            gate.stop(userInitiated = true) { releaseStop.await() }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            gate.start(userInitiated = true, stillRequested = { false }) { "stale manual restart" }
        }
        releaseStop.complete(Unit)
        stop.await()
        assertNull(pending.await())
        assertTrue(gate.wasExplicitlyStopped)
    }

    @Test
    fun stoppingOneRuntimeDoesNotChangeTheGlobalUserIntent() = runBlocking {
        val gate = DshRuntimeStartGate()
        gate.stop(userInitiated = false) {}
        assertFalse(gate.wasExplicitlyStopped)
        assertEquals("other-runtime", gate.start(userInitiated = false) { "other-runtime" })
        gate.stop(userInitiated = true) {}
        gate.stop(userInitiated = false) {}
        assertTrue(gate.wasExplicitlyStopped)
    }
}
