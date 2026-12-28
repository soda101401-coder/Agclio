package com.agclio.ui.components

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.Window
import android.webkit.WebView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

internal suspend fun exportPreviewPngToGallery(
    context: Context,
    webView: WebView,
    window: Window? = webView.context.findActivity()?.window,
    filePrefix: String = "Agclio_Preview"
): Result<String> {
    val bitmap = capturePreviewBitmap(webView, window)
        ?: return Result.failure(IllegalStateException("Capture failed"))
    return try {
        savePreviewBitmapAsPng(context, bitmap, filePrefix)
    } finally {
        bitmap.recycle()
    }
}

internal fun printPreviewWebViewToPdf(
    context: Context,
    webView: WebView,
    jobTitle: String
): Result<Unit> = runCatching {
    val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
        ?: error("PrintManager unavailable")
    val adapter = webView.createPrintDocumentAdapter(jobTitle)
    printManager.print(jobTitle, adapter, PrintAttributes.Builder().build())
}

private suspend fun savePreviewBitmapAsPng(
    context: Context,
    bitmap: Bitmap,
    filePrefix: String
): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${filePrefix}_$stamp.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Agclio")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                } ?: error("OutputStream unavailable")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                fileName
            } catch (failure: Exception) {
                resolver.delete(uri, null, null)
                throw failure
            }
        } else {
            val dir = File(context.cacheDir, "agclio-exports").apply { mkdirs() }
            val file = File(dir, fileName)
            file.outputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
            file.name
        }
    }
}
