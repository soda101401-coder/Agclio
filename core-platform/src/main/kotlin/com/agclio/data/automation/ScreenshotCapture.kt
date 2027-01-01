package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Android applies the display screenshot interval per accessibility connection.
 * Calls are serialized by AutomationControl. Retain only the request time, never the image.
 */
internal class ScreenshotPacer(
    private val nowMs: () -> Long = SystemClock::uptimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private var lastRequest: Long? = null

    suspend fun <T> capture(checkAccess: () -> Unit, request: suspend () -> Result<T>): Result<T> {
        var earliest = lastRequest?.plus(INTERVAL_MS)
        var firstAttempt = 0L
        var retries = 0
        while (true) {
            val remaining = (earliest ?: 0L) - nowMs()
            if (remaining > 0L) sleep(remaining)
            currentCoroutineContext().ensureActive()
            checkAccess()
            val start = nowMs()
            if (retries == 0) firstAttempt = start
            lastRequest = start
            val result = request()
            val failure = result.exceptionOrNull() as? AutomationAccessibilityService.ScreenshotError
            if (failure?.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT || retries == 2) {
                return result
            }
            // Only an explicit rate limit can retry. Bound longer vendor intervals from
            // the first attempt instead of adding a full delay after every callback.
            retries++
            earliest = firstAttempt + if (retries == 1) INTERVAL_MS else 1_100L
        }
    }

    private companion object {
        // AOSP rejects intervals <= 333 ms. Leave a small margin for Binder scheduling.
        const val INTERVAL_MS = 350L
    }
}

/** The callback only transfers ownership. Copy pixels off the main thread at the consumer. */
internal suspend fun AutomationAccessibilityService.captureDisplay(
    displayId: Int, checkAccess: () -> Unit,
): Result<AccessibilityService.ScreenshotResult> {
    val start = SystemClock.uptimeMillis()
    var attempts = 0
    var requested = start
    val result = screenshotPacer.capture<AccessibilityService.ScreenshotResult>(checkAccess) {
        attempts++
        requested = SystemClock.uptimeMillis()
        suspendCancellableCoroutine<Result<AccessibilityService.ScreenshotResult>> { continuation ->
            takeScreenshot(displayId, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    continuation.resume(Result.success(screenshot), onCancellation = { _, value, _ ->
                        value.getOrNull()?.hardwareBuffer?.close()
                    })
                }

                override fun onFailure(errorCode: Int) {
                    continuation.resume(Result.failure(AutomationAccessibilityService.ScreenshotError(errorCode)))
                }
            })
        }
    }
    Log.d("AndroidPhoneHost", "display=$displayId captureAttempts=$attempts beforeCaptureMs=${requested - start} " +
        "captureMs=${SystemClock.uptimeMillis() - requested}")
    return result
}
