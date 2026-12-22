package ai.antigem.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import android.webkit.WebView
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

suspend fun capturePreviewBitmap(
    webView: WebView,
    window: Window? = webView.context.findActivity()?.window
): Bitmap? {
    if (!webView.isAttachedToWindow || webView.width <= 0 || webView.height <= 0) return null
    val width = webView.width
    val height = webView.height
    fun newBitmap(): Bitmap? = runCatching { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }.getOrNull()
    var bitmap = newBitmap() ?: return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window != null) {
        val location = IntArray(2)
        webView.getLocationInWindow(location)
        val rect = Rect(location[0], location[1], location[0] + width, location[1] + height)
        val pixelCopyBitmap = bitmap
        val copied = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                runCatching {
                    PixelCopy.request(
                        window,
                        rect,
                        pixelCopyBitmap,
                        { result ->
                            if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
                            else pixelCopyBitmap.recycle()
                        },
                        Handler(Looper.getMainLooper()),
                    )
                }.onFailure { if (cont.isActive) cont.resume(false) }
            }
        }
        if (copied == true) return bitmap
        // PixelCopy can still be writing after a timeout. Its callback releases that bitmap.
        if (copied == null) bitmap = newBitmap() ?: return null
    }
    return runCatching {
        webView.draw(Canvas(bitmap))
        bitmap
    }.getOrElse {
        bitmap.recycle()
        null
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal suspend fun stagePreviewScreenshot(context: Context, webView: WebView, window: Window?): File? {
    val bitmap = capturePreviewBitmap(webView, window)
    if (bitmap == null) return null
    return try {
        withContext(Dispatchers.IO) {
            runCatching {
                val directory = File(context.cacheDir, "web-preview").apply { mkdirs() }
                val file = File.createTempFile("webpage-", ".png", directory)
                try {
                    check(file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) })
                    file
                } catch (failure: Exception) {
                    file.delete()
                    throw failure
                }
            }.getOrNull()
        }
    } finally {
        bitmap.recycle()
    }
}
