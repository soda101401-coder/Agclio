package ai.antigem.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeBridgeWakeTest {
    @Test fun foregroundAndConfirmedIdleDoNotKeepASeparateNativeWakeLease() {
        assertFalse(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.RUNNING, foreground = true, nativeIdleConfirmed = false))
        assertFalse(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.RUNNING, foreground = false, nativeIdleConfirmed = true))
        assertFalse(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.IDLE, foreground = false, nativeIdleConfirmed = false))
        assertFalse(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.FAILED, foreground = false, nativeIdleConfirmed = false))
    }

    @Test fun headlessWorkRetainsTheLeaseAndStopCanReap() {
        assertTrue(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.STARTING, foreground = true, nativeIdleConfirmed = false))
        assertTrue(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.RUNNING, foreground = false, nativeIdleConfirmed = false))
        assertTrue(runtimeBridgeNeedsWake(RuntimeSharedBridgePhase.STOPPING, foreground = false, nativeIdleConfirmed = true))
    }
}
