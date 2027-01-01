package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTimingTest {
    @Test fun screenshotSpacingCountsCaptureEncodingAndOtherWork() = runBlocking {
        var now = 1_000L
        val waits = mutableListOf<Long>()
        val pacer = ScreenshotPacer({ now }) { waits.add(it); now += it }
        suspend fun shot(display: Int) = pacer.capture({}) {
            now += 130L
            Result.success(display)
        }.getOrThrow()

        assertEquals(0, shot(0))
        now += 70L
        assertEquals(23, shot(23))
        now += 300L
        assertEquals(0, shot(0))
        assertEquals(listOf(150L), waits)
    }

    @Test fun onlyRateLimitsRetryAndCallbackTimeCountsTowardTheDeadline() = runBlocking {
        var now = 0L
        val pacer = ScreenshotPacer({ now }) { now += it }
        val starts = mutableListOf<Long>()
        val limited = AutomationAccessibilityService.ScreenshotError(
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
        )
        var checks = 0
        val result = pacer.capture<Unit>({ checks++ }) {
            starts.add(now)
            now += 40L
            Result.failure(limited)
        }
        assertSame(limited, result.exceptionOrNull())
        assertEquals(listOf(0L, 350L, 1_100L), starts)
        assertEquals(3, checks)
    }

    @Test fun secureWindowAndPermissionFailuresNeverRetry() = runBlocking {
        for (code in listOf(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW,
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS)) {
            val pacer = ScreenshotPacer({ 0L }) { error("Unexpected delay") }
            val denied = AutomationAccessibilityService.ScreenshotError(code)
            var attempts = 0
            val result = pacer.capture<Unit>({}) { attempts++; Result.failure(denied) }
            assertSame(denied, result.exceptionOrNull())
            assertEquals(1, attempts)
        }
    }

    @Test fun revocationAndCancellationDuringSpacingPreventAnotherCapture() = runBlocking {
        for (cancel in listOf(false, true)) {
            var revoked = false
            val pacer = ScreenshotPacer({ 0L }) {
                if (cancel) throw CancellationException("cancelled")
                revoked = true
            }
            var attempts = 0
            suspend fun shot() = pacer.capture({ check(!revoked) }) { Result.success(++attempts) }
            shot()
            val failure = runCatching { shot() }.exceptionOrNull()
            if (cancel) assertTrue(failure is CancellationException) else assertTrue(revoked && failure != null)
            assertEquals(1, attempts)
        }
    }

    @Test fun anEventDuringDispatchAlreadySatisfiesTheFirstWait() = runBlocking {
        val changes = MutableStateFlow(1L)
        var reads = 0
        // A changed baseline checks the remaining budget immediately. An unchanged
        // one would time out on the first wait and never consult the clock again.
        awaitUiIdle(changes, baseline = 0L, nowMs = { 2_000L * reads++ })
        assertEquals(2, reads)
    }

    @Test fun newWindowEvictsEveryFrameEvenAfterTheRingWraps() {
        val guard = AutomationFrameGuard(maxCachedFrames = 2)
        fun add(generation: Long) = guard.recordScreenshot(generation, 100, 200, 200, 400).frameId
        val first = add(1)
        val second = add(1)
        val third = add(1)
        assertNull(guard.get(first))
        assertTrue(guard.claimScroll(second, 1) is ScrollClaim.Allowed)
        val next = add(2)
        assertNull(guard.get(second))
        assertNull(guard.get(third))
        assertTrue(guard.claimScroll(next, 2) is ScrollClaim.Allowed)
    }
}
