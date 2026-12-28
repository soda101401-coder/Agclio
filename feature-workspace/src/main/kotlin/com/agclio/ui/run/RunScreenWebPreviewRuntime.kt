package com.agclio.ui.run

import com.agclio.data.webpreview.WebPreviewHost
import com.agclio.data.webpreview.WebPreviewViewport
import com.agclio.data.webpreview.previewOwnerChanged
import com.agclio.ui.components.PreviewWebView
import com.agclio.ui.components.capturePreviewBitmap
import android.content.Context
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebSettings
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

internal fun createDevPreviewWebView(
    context: Context,
    initialUrl: String,
    isDesktop: Boolean,
    onAttach: (PreviewWebView) -> Unit,
    onPageChanged: (view: PreviewWebView, url: String, title: String, loading: Boolean, canBack: Boolean, canForward: Boolean) -> Unit,
    onPageReady: (PreviewWebView) -> Unit,
    onLoadError: (PreviewWebView, String) -> Unit,
    onRendererGone: (PreviewWebView) -> Unit,
): PreviewWebView = PreviewWebView(context).apply {
    settings.loadWithOverviewMode = true
    settings.cacheMode = WebSettings.LOAD_DEFAULT
    settings.builtInZoomControls = true
    if (isDesktop) settings.userAgentString = DESKTOP_USER_AGENT
    CookieManager.getInstance().setAcceptCookie(true)
    onNavigationStarted = { onPageChanged(this, it, title.orEmpty(), true, canGoBack(), canGoForward()) }
    onNavigationFinished = { onPageChanged(this, it, title.orEmpty(), false, canGoBack(), canGoForward()) }
    onPageVisible = { onPageReady(this) }
    onLoadFailure = { onLoadError(this, it) }
    onRendererExit = { onRendererGone(this) }
    onAttach(this)
    openPreviewUrl(initialUrl)
}

private fun parseWebViewEvalJson(raw: String): JSONObject {
    if (raw == "null" || raw.isBlank()) return JSONObject().put("ok", false).put("error", "Empty JS result")
    val unwrapped = runCatching {
        if (raw.startsWith("\"") && raw.endsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
    }.getOrDefault(raw)
    return runCatching { JSONObject(unwrapped) }.getOrElse {
        JSONObject().put("ok", true).put("value", unwrapped)
    }
}


internal fun createDevPreviewHost(
    context: Context,
    activeView: () -> PreviewWebView?,
    loadTarget: (String) -> Unit,
    applyViewport: (PreviewWebView, WebPreviewViewport) -> Unit
): WebPreviewHost = object : WebPreviewHost {
    override suspend fun navigate(url: String): JSONObject = withPage {
        loadTarget(url)
        JSONObject().put("ok", true).put("url", url).put("loaded", false).put("note", "Navigation requested; wait for the page before taking a snapshot.")
    }

    override suspend fun reload(): JSONObject = reload { true }

    override suspend fun reload(isCurrent: () -> Boolean): JSONObject = withPage { view ->
        if (!isCurrent()) return@withPage previewOwnerChanged()
        if (view.reloadPreview()) JSONObject().put("ok", true).put("op", "reload")
        else previewError("No page to reload")
    }

    override suspend fun goBack(): JSONObject = withPage { view ->
        if (view.canGoBack()) {
            view.goBack()
            JSONObject().put("ok", true).put("op", "back")
        } else previewError("No previous page in browser history")
    }

    override suspend fun goForward(): JSONObject = withPage { view ->
        if (view.canGoForward()) {
            view.goForward()
            JSONObject().put("ok", true).put("op", "forward")
        } else previewError("No forward page in browser history")
    }

    override suspend fun setViewport(viewport: WebPreviewViewport): JSONObject = withPage { view ->
        applyViewport(view, viewport)
        JSONObject().put("ok", true).put("viewport", viewport.name.lowercase())
    }

    override suspend fun evaluateJson(script: String): JSONObject = evaluateJson(script) { true }

    override suspend fun evaluateJson(script: String, isCurrent: () -> Boolean): JSONObject = withPage { view ->
        if (!isCurrent()) return@withPage previewOwnerChanged()
        val raw = withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine<String?> { cont ->
                view.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value)
                }
            }
        }
        if (!isCurrent() || activeView() !== view) return@withPage previewOwnerChanged()
        if (raw == null) previewError("JavaScript evaluation timed out") else parseWebViewEvalJson(raw)
    }

    override suspend fun captureScreenshot(savePath: String?): JSONObject = withPage { view ->
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) {
            return@withPage previewError("WebView is not currently visible")
        }
        val bitmap = capturePreviewBitmap(view) ?: return@withPage previewError("Screenshot capture failed")
        try {
            val outFile = withContext(Dispatchers.IO) {
                val file = if (!savePath.isNullOrBlank()) {
                    File(savePath).also { it.parentFile?.mkdirs() }
                } else {
                    val dir = File(context.cacheDir, "web-preview").apply { mkdirs() }
                    File(dir, "preview-${System.currentTimeMillis()}.png")
                }
                check(file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 92, it) })
                file
            }
            JSONObject().put("ok", true).put("path", outFile.absolutePath)
                .put("width", bitmap.width).put("height", bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun withPage(action: suspend (PreviewWebView) -> JSONObject): JSONObject =
        withContext(Dispatchers.Main) {
            val view = activeView()?.takeUnless { it.rendererGone } ?: return@withContext previewError("WebView not ready")
            action(view)
        }
}

private fun previewError(message: String) = JSONObject().put("ok", false).put("error", message)
