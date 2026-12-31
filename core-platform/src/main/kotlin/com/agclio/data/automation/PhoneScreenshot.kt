package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.agclio.data.adb.AdbConnectManager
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

/** The socket carries JPEG bytes directly. Only the MCP transport needs a Base64 image item. */
internal suspend fun phoneScreenshot(
    context: Context,
    service: AutomationAccessibilityService,
    args: JSONObject,
    binary: ((ByteArray) -> Unit)?,
): JSONObject {
    val width = args.optInt("max_width", DEFAULT_SCREENSHOT_MAX_WIDTH).coerceIn(200, 4000)
    val quality = args.optInt("quality", DEFAULT_SCREENSHOT_QUALITY).coerceIn(10, 100)
    val genBefore = service.currentWindowGeneration()
    val bitmap = if (AndroidAutomation.canTakeScreenshots()) {
        val shot = service.screenshot()
        val err = shot.exceptionOrNull()
        if (err is AutomationAccessibilityService.ScreenshotError &&
            err.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
        ) {
            return sensitiveScreenshotResult(AndroidAutomation.foreground(service))
        }
        shot.getOrThrow()
    } else {
        val device = AdbConnectManager.ensureConnected() ?: error("Screenshots need Android 11+ or ADB.")
        val encoded = AdbConnectManager.runAdb(device, "exec-out screencap -p | base64 | tr -d '\\n'", 30).output.trim()
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("adb screencap failed")
    }
    try {
        val scaled = if (bitmap.width > width) {
            Bitmap.createScaledBitmap(bitmap, width, (bitmap.height * width / bitmap.width).coerceAtLeast(1), true)
        } else bitmap
        try {
            val jpeg = ByteArrayOutputStream().also {
                check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, it)) { "JPEG encoding failed" }
            }.toByteArray()
            val (w, h) = AndroidAutomation.screenSize(context)
            val frame = AndroidAutomation.frameGuard.recordScreenshot(
                windowGeneration = genBefore,
                imageWidth = scaled.width,
                imageHeight = scaled.height,
                screenWidth = w,
                screenHeight = h,
            )
            val factor = w.toFloat() / scaled.width
            val size = "${scaled.width}x${scaled.height}"
            val note = if (factor in 0.99f..1.01f) "Frame ${frame.frameId} ($size); image pixels are screen pixels."
                else "Frame ${frame.frameId} ($size of ${w}x$h): pass frame_id=\"${frame.frameId}\" with image_coordinates=true, or multiply image coordinates by ${"%.3f".format(Locale.US, factor)} for screen pixels."
            val content = JSONArray()
            if (binary == null) {
                content.put(JSONObject().put("type", "image").put("mimeType", "image/jpeg")
                    .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)))
            } else {
                check(jpeg.size <= 16 * 1024 * 1024 - 4096) { "Screenshot too large. Lower max_width or quality." }
                binary(jpeg)
            }
            content.put(JSONObject().put("type", "text").put("text", "$note ${AndroidAutomation.foreground(service)}"))
            return JSONObject().put("content", content)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    } finally {
        bitmap.recycle()
    }
}
