package ai.antigem.ui.run

import android.annotation.SuppressLint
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
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

@SuppressLint("SetJavaScriptEnabled")
internal fun createDevPreviewWebView(
    context: Context,
    initialUrl: String,
    isDesktop: Boolean,
    onAttach: (WebView) -> Unit,
    onPageChanged: (url: String, title: String, loading: Boolean, canBack: Boolean, canForward: Boolean) -> Unit,
    onPageReady: (WebView) -> Unit,
    onRendererGone: (WebView) -> Unit,
): WebView = WebView(context).apply {
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    if (isDesktop) settings.userAgentString = DESKTOP_USER_AGENT
    CookieManager.getInstance().setAcceptCookie(true)
    webChromeClient = WebChromeClient()
    webViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            onPageChanged(url.orEmpty(), view.title.orEmpty(), true, view.canGoBack(), view.canGoForward())
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            onPageReady(view)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            onPageReady(view)
            onPageChanged(url.orEmpty(), view.title.orEmpty(), false, view.canGoBack(), view.canGoForward())
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onRendererGone(view)
            return true
        }
    }
    onAttach(this)
    if (initialUrl.isNotBlank()) loadUrl(initialUrl)
}

internal fun parseWebViewEvalJson(raw: String): JSONObject {
    if (raw == "null" || raw.isBlank()) return JSONObject().put("ok", false).put("error", "Empty JS result")
    val unwrapped = runCatching {
        if (raw.startsWith("\"") && raw.endsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
    }.getOrDefault(raw)
    return runCatching { JSONObject(unwrapped) }.getOrElse {
        JSONObject().put("ok", true).put("value", unwrapped)
    }
}

internal suspend fun captureWebViewBitmap(webView: WebView, context: Context): Bitmap? {
    val bitmap = runCatching {
        Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
    }.getOrNull() ?: return null
    val window = context.findActivity()?.window
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window != null) {
        val location = IntArray(2)
        webView.getLocationInWindow(location)
        val rect = Rect(location[0], location[1], location[0] + webView.width, location[1] + webView.height)
        val ok = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                runCatching {
                    PixelCopy.request(
                        window,
                        rect,
                        bitmap,
                        { result -> if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS) },
                        Handler(Looper.getMainLooper()),
                    )
                }.onFailure { if (cont.isActive) cont.resume(false) }
            }
        } == true
        if (ok) return bitmap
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
