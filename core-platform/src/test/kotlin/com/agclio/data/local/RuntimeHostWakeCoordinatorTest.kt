package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHostWakeCoordinatorTest {
    private class FakeWakeLocks : RuntimeHostWakeLocks {
        override var isCpuHeld: Boolean = false
        override var isWifiHeld: Boolean = false
        val cpuAcquireTimeouts = mutableListOf<Long>()
        var cpuReleaseCount = 0
        var wifiAcquireCount = 0
        var wifiReleaseCount = 0
        var throwOnCpuRelease = false

        override fun acquireCpu(timeoutMs: Long) {
            isCpuHeld = true
            cpuAcquireTimeouts += timeoutMs
        }

        override fun releaseCpu() {
            cpuReleaseCount++
            isCpuHeld = false
            if (throwOnCpuRelease) error("simulated cpu release failure")
        }

        override fun acquireWifi() {
            if (!isWifiHeld) {
                isWifiHeld = true
                wifiAcquireCount++
            }
        }

        override fun releaseWifi() {
            if (isWifiHeld) {
                isWifiHeld = false
                wifiReleaseCount++
            }
        }
    }

    @Test fun syncAcquiresAndReleasesCpuAndWifiLocksTogether() {
        var now = 1_000L
        val fake = FakeWakeLocks()
        val coordinator = RuntimeHostWakeCoordinator(fake, clockMs = { now })

        coordinator.sync(needed = true, hasNonInteractiveJob = true)
        assertTrue(coordinator.isCpuHeld)
        assertTrue(fake.isWifiHeld)
        assertEquals(listOf(RuntimeHostWakeCoordinator.ACTIVE_BUILD_WAKE_TIMEOUT_MS), fake.cpuAcquireTimeouts)
        assertEquals(1, fake.wifiAcquireCount)

        // Calling sync again before throttle window does not re-acquire either lock.
        now += 10_000L
        coordinator.sync(needed = true, hasNonInteractiveJob = true)
        assertEquals(1, fake.cpuAcquireTimeouts.size)
        assertEquals(1, fake.wifiAcquireCount)

        // Idle releases both CPU and Wi-Fi locks.
        coordinator.sync(needed = false, hasNonInteractiveJob = false)
        assertFalse(coordinator.isCpuHeld)
        assertFalse(fake.isWifiHeld)
        assertEquals(1, fake.cpuReleaseCount)
        assertEquals(1, fake.wifiReleaseCount)
    }

    @Test fun noteActiveIoRefreshesCpuAndWifiWithThrottleAndForegroundGuard() {
        var now = 5_000L
        val fake = FakeWakeLocks()
        val coordinator = RuntimeHostWakeCoordinator(fake, clockMs = { now })

        coordinator.noteActiveIo(foreground = false)
        assertFalse(coordinator.isCpuHeld)
        assertFalse(fake.isWifiHeld)

        coordinator.noteActiveIo(foreground = true)
        assertTrue(coordinator.isCpuHeld)
        assertTrue(fake.isWifiHeld)
        assertEquals(listOf(RuntimeHostWakeCoordinator.ACTIVE_PTY_WAKE_TIMEOUT_MS), fake.cpuAcquireTimeouts)
        assertEquals(1, fake.wifiAcquireCount)

        // Within 30s throttle window, no refresh occurs.
        now += 15_000L
        coordinator.noteActiveIo(foreground = true)
        assertEquals(1, fake.cpuAcquireTimeouts.size)

        // Past throttle window, CPU refreshes and Wi-Fi re-acquires if dropped.
        now += 20_000L
        fake.isWifiHeld = false
        coordinator.noteActiveIo(foreground = true)
        assertEquals(2, fake.cpuAcquireTimeouts.size)
        assertTrue(fake.isWifiHeld)
        assertEquals(2, fake.wifiAcquireCount)
    }

    @Test fun releaseAllReleasesWifiEvenIfCpuReleaseThrowsAndBlocksFurtherAcquires() {
        val fake = FakeWakeLocks().apply { throwOnCpuRelease = true }
        val coordinator = RuntimeHostWakeCoordinator(fake, clockMs = { 10_000L })

        coordinator.sync(needed = true, hasNonInteractiveJob = false)
        assertTrue(fake.isCpuHeld)
        assertTrue(fake.isWifiHeld)

        coordinator.releaseAll()
        assertFalse(fake.isCpuHeld)
        assertFalse(fake.isWifiHeld)
        assertEquals(1, fake.wifiReleaseCount)

        coordinator.noteActiveIo(foreground = true)
        coordinator.sync(needed = true, hasNonInteractiveJob = true)
        assertFalse(fake.isCpuHeld)
        assertFalse(fake.isWifiHeld)
    }
}
