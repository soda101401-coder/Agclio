package ai.antigem.data.automation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import ai.antigem.data.adb.AdbConnectManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** The socket carries JPEG bytes directly. Only the MCP transport needs a Base64 image item. */
internal suspend fun phoneScreenshot(
    context: Context,
    service: AutomationAccessibilityService,
    args: JSONObject,
    binary: ((ByteArray) -> Unit)?,
): JSONObject {
    val width = args.optInt("max_width", 1080).coerceIn(200, 4000)
    val quality = args.optInt("quality", 70).coerceIn(10, 100)
    val bitmap = if (AndroidAutomation.canTakeScreenshots()) {
        service.screenshot().getOrThrow()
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
            val factor = w.toFloat() / scaled.width
            val size = "${scaled.width}x${scaled.height}"
            val note = if (factor in 0.99f..1.01f) "Screenshot $size; image pixels are screen pixels."
                else "Screenshot $size of a ${w}x$h screen: multiply image coordinates by ${"%.3f".format(factor)} for android_tap/android_swipe."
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
