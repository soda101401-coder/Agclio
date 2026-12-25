package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeExitLeaseTest {
    @Test fun repeatedBackgroundActivityDoesNotExtendIdleGrace() {
        val since = runtimeBackgroundSince(false, null, 1_000L)
        assertEquals(1_000L, since)
        assertEquals(since, runtimeBackgroundSince(false, since, 16_000L))
        assertNull(runtimeBackgroundSince(true, since, 16_001L))
        assertEquals(17_000L, runtimeBackgroundSince(false, null, 17_000L))
    }

    @Test fun explicitExitFencesEarlierAndInFlightLaunchesButAllowsLaterWork() {
        val gate = RuntimeExitAdmission()
        assertTrue(gate.permitsStart(50L))
        gate.begin(100L)
        assertFalse(gate.permitsStart(90L))
        assertFalse(gate.permitsStart(101L))
        gate.finish()
        assertFalse(gate.permitsStart(100L))
        assertTrue(gate.permitsStart(101L))
    }

    @Test fun nativeStopRequiresSameOwnerAndRealCleanupNotAStoppedLabel() {
        assertFalse(runtimeExitBridgeConfirmed(true, "old", "new", RuntimeSharedBridgePhase.IDLE))
        assertFalse(runtimeExitBridgeConfirmed(true, "old", "old", RuntimeSharedBridgePhase.FAILED))
        assertFalse(runtimeExitBridgeConfirmed(true, "old", "old", RuntimeSharedBridgePhase.STOPPING))
        assertTrue(runtimeExitBridgeConfirmed(true, "old", "old", RuntimeSharedBridgePhase.IDLE))
        assertTrue(runtimeExitBridgeConfirmed(false, null, null, RuntimeSharedBridgePhase.IDLE))
        assertFalse(runtimeExitBridgeConfirmed(false, null, "new", RuntimeSharedBridgePhase.RUNNING))
    }
}
