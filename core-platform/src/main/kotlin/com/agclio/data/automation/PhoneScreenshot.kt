package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import android.util.Log
import android.view.Display
import com.agclio.data.adb.AdbConnectManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

internal const val DEFAULT_SCREENSHOT_MAX_WIDTH = 720
internal const val DEFAULT_SCREENSHOT_QUALITY = 60

internal fun sensitiveScreenshotResult(foreground: String): JSONObject {
    val payload = JSONObject()
        .put("is_sensitive", true)
        .put("requires_human_takeover", true)
        .put("reason", "secure_window")
        .put("foreground", foreground)
        .put(
            "message",
            "This screen is protected by FLAG_SECURE (such as a banking, payment, or password screen). " +
                "Do not retry screenshots. Pause and ask the user to complete this step manually."
        )
    return JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
        .put("isError", false)
}

internal class PhoneJpeg(
    val bytes: ByteArray, val width: Int, val height: Int, val region: ScreenshotRegion?,
    private val sourceWidth: Int, private val sourceHeight: Int,
) {
    fun record(guard: AutomationFrameGuard, generation: Long, w: Int, h: Int): FrameObservation {
        check(region == null || (sourceWidth == w && sourceHeight == h)) {
            "Display dimensions changed while capturing the region. Read the screen again."
        }
        return guard.recordScreenshot(generation, width, height, w, h, region)
    }

    fun content(displayId: Int, binary: ((ByteArray) -> Unit)?): JSONArray = JSONArray().apply {
        val start = System.nanoTime()
        if (binary == null) {
            put(JSONObject().put("type", "image").put("mimeType", "image/jpeg")
                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)))
        } else {
            check(bytes.size <= 16 * 1024 * 1024 - 4096) { "Screenshot too large. Lower max_width or quality." }
            binary(bytes)
        }
        Log.d("AndroidPhoneHost", "display=$displayId packMs=${(System.nanoTime() - start) / 1_000_000}")
    }
}

/** Close even if cancellation wins the dispatcher handoff. Never store a screen between requests. */
internal suspend fun capturePhoneJpeg(
    service: AutomationAccessibilityService, displayId: Int, args: JSONObject, checkAccess: () -> Unit,
): PhoneJpeg {
    val result = service.captureDisplay(displayId, checkAccess).getOrThrow()
    val buffer = result.hardwareBuffer
    try {
        return withContext(Dispatchers.Default) {
            val start = System.nanoTime()
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: error("No target display screenshot.")
            val bitmap = try {
                wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: error("No target display pixels.")
            } finally {
                wrapped.recycle()
            }
            encodeScreenshot(bitmap, args, displayId, start)
        }
    } finally {
        buffer.close()
    }
}

internal fun encodeScreenshot(bitmap: Bitmap, args: JSONObject, displayId: Int, start: Long): PhoneJpeg {
    try {
        val area = ScreenshotRegion.parse(args, bitmap.width, bitmap.height)
        val width = args.optInt("max_width", DEFAULT_SCREENSHOT_MAX_WIDTH).coerceIn(200, 4000)
        val quality = args.optInt("quality", DEFAULT_SCREENSHOT_QUALITY).coerceIn(10, 100)
        // Crop and scale in a single allocation. Full-screen callers retain their original path.
        val scaled = when {
            area != null -> {
                val matrix = if (area.width <= width) null else Matrix().apply {
                    val scale = width.toFloat() / area.width
                    setScale(scale, scale.coerceAtLeast(1f / area.height))
                }
                Bitmap.createBitmap(bitmap, area.x, area.y, area.width, area.height, matrix, true)
            }
            bitmap.width > width -> Bitmap.createScaledBitmap(bitmap, width, (bitmap.height * width / bitmap.width).coerceAtLeast(1), true)
            else -> bitmap
        }
        try {
            val prepared = System.nanoTime()
            val jpeg = ByteArrayOutputStream(32 * 1024).also {
                check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, it)) { "JPEG encoding failed" }
            }.toByteArray()
            Log.d("AndroidPhoneHost", "display=$displayId prepareMs=${(prepared - start) / 1_000_000} " +
                "jpegMs=${(System.nanoTime() - prepared) / 1_000_000} bytes=${jpeg.size}")
            return PhoneJpeg(jpeg, scaled.width, scaled.height, area, bitmap.width, bitmap.height)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    } finally {
        bitmap.recycle()
    }
}

/** The socket carries JPEG bytes directly. Only the MCP transport needs a Base64 image item. */
internal suspend fun phoneScreenshot(
    context: Context, service: AutomationAccessibilityService, args: JSONObject,
    binary: ((ByteArray) -> Unit)?, checkActive: () -> Unit,
): JSONObject {
    var generation = service.currentWindowGeneration()
    val image = if (AndroidAutomation.canTakeScreenshots()) {
        try {
            capturePhoneJpeg(service, Display.DEFAULT_DISPLAY, args) {
                checkActive()
                generation = service.currentWindowGeneration()
            }
        } catch (failure: AutomationAccessibilityService.ScreenshotError) {
            if (failure.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) throw failure
            return sensitiveScreenshotResult(AndroidAutomation.foreground(service))
        }
    } else {
        val device = AdbConnectManager.ensureConnected() ?: error("Screenshots need Android 11+ or ADB.")
        val encoded = AdbConnectManager.runAdb(device, "exec-out screencap -p | base64 | tr -d '\\n'", 30).output.trim()
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("adb screencap failed")
        encodeScreenshot(bitmap, args, Display.DEFAULT_DISPLAY, System.nanoTime())
    }
    checkActive()
    val (w, h) = AndroidAutomation.screenSize(context)
    val frame = image.record(AndroidAutomation.frameGuard, generation, w, h)
    val factor = w.toFloat() / image.width
    val size = "${image.width}x${image.height}"
    val note = image.region?.note(frame) ?: if (factor in 0.99f..1.01f) "Frame ${frame.frameId} ($size); image pixels are screen pixels."
        else "Frame ${frame.frameId} ($size of ${w}x$h): pass frame_id=\"${frame.frameId}\" with image_coordinates=true, or multiply image coordinates by ${"%.3f".format(Locale.US, factor)} for screen pixels."
    val content = image.content(Display.DEFAULT_DISPLAY, binary)
    content.put(JSONObject().put("type", "text").put("text", "$note ${AndroidAutomation.foreground(service)}"))
    return JSONObject().put("content", content)
}
