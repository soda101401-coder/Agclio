package com.agclio.data.automation.background

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Base64
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.DEFAULT_SCREENSHOT_MAX_WIDTH
import com.agclio.data.automation.DEFAULT_SCREENSHOT_QUALITY
import com.agclio.data.automation.sensitiveScreenshotResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/** Respect the actual display screenshot policy; never substitute a preview of a protected window. */
internal object ExperimentalPhoneCapture {
    suspend fun screenshot(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        args: JSONObject, binary: ((ByteArray) -> Unit)?, checkActive: () -> Unit,
    ): JSONObject {
        checkActive()
        val genBefore = service.currentSecondaryWindowGeneration()
        val start = System.nanoTime()
        val captured = suspendCancellableCoroutine<Result<AccessibilityService.ScreenshotResult>> { continuation ->
            service.takeScreenshot(scope.displayId, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    if (continuation.isActive) continuation.resume(Result.success(screenshot), onCancellation = { _, value, _ ->
                        value.getOrNull()?.hardwareBuffer?.close()
                    })
                    else screenshot.hardwareBuffer.close()
                }
                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) continuation.resume(Result.failure(AutomationAccessibilityService.ScreenshotError(errorCode)))
                }
            })
        }
        val received = System.nanoTime()
        val failure = captured.exceptionOrNull()
        if (failure is AutomationAccessibilityService.ScreenshotError &&
            failure.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
            return sensitiveScreenshotResult("Secondary display #${scope.displayId}")
        }
        val result = captured.getOrThrow()
        val buffer = result.hardwareBuffer
        try {
            return withContext(Dispatchers.Default) {
                checkActive()
                val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: error("No target display screenshot.")
                val bitmap = wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: error("No target display pixels.")
                try {
                    val width = args.optInt("max_width", DEFAULT_SCREENSHOT_MAX_WIDTH).coerceIn(200, 4000)
                    val quality = args.optInt("quality", DEFAULT_SCREENSHOT_QUALITY).coerceIn(10, 100)
                    val scaled = if (bitmap.width > width) Bitmap.createScaledBitmap(
                        bitmap, width, (bitmap.height * width / bitmap.width).coerceAtLeast(1), true
                    ) else bitmap
                    try {
                        val prepared = System.nanoTime()
                        val jpeg = ByteArrayOutputStream(32 * 1024).also {
                            check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, it))
                        }.toByteArray()
                        val encoded = System.nanoTime()
                        checkActive()
                        val content = JSONArray()
                        if (binary == null) content.put(JSONObject().put("type", "image").put("mimeType", "image/jpeg")
                            .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)))
                        else {
                            check(jpeg.size <= 16 * 1024 * 1024 - 4096) { "Screenshot too large." }
                            binary(jpeg)
                        }
                        android.util.Log.d("AndroidPhoneHost", "display=${scope.displayId} captureMs=${(received - start) / 1_000_000} " +
                            "prepareMs=${(prepared - received) / 1_000_000} jpegMs=${(encoded - prepared) / 1_000_000} " +
                            "packMs=${(System.nanoTime() - encoded) / 1_000_000} bytes=${jpeg.size}")
                        val frame = ExperimentalPhoneAutomation.frameGuard.recordScreenshot(
                            windowGeneration = genBefore,
                            imageWidth = scaled.width,
                            imageHeight = scaled.height,
                            screenWidth = scope.width,
                            screenHeight = scope.height,
                        )
                        val note = if (scaled.width == scope.width && scaled.height == scope.height) {
                            "Frame ${frame.frameId} (Secondary display #${scope.displayId}, ${scaled.width}x${scaled.height}); image pixels are display pixels."
                        } else {
                            "Frame ${frame.frameId} (Secondary display #${scope.displayId}, ${scaled.width}x${scaled.height} of ${scope.width}x${scope.height}): " +
                                "pass frame_id=\"${frame.frameId}\" with image_coordinates=true, or scale coordinates to display dimensions."
                        }
                        content.put(JSONObject().put("type", "text").put("text", note))
                        JSONObject().put("content", content)
                    } finally { if (scaled !== bitmap) scaled.recycle() }
                } finally { bitmap.recycle(); wrapped.recycle() }
            }
        } finally { buffer.close() }
    }
}
