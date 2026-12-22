package ai.antigem.ui.components

import ai.antigem.core.resources.R
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewOutlineProvider
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

internal class InteractiveUiJsBridge(
    private val context: Context,
    private val onToast: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    var onHeight: ((Int) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @JavascriptInterface
    fun showToast(message: String) {
        mainHandler.post { onToast(message) }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        mainHandler.post {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Interactive UI", text)
            clipboard.setPrimaryClip(clip)
            onToast("已复制到剪贴板")
        }
    }

    @JavascriptInterface
    fun onHeight(cssHeight: Int) {
        if (cssHeight > 0) {
            mainHandler.post { onHeight?.invoke(cssHeight) }
        }
    }

    @JavascriptInterface
    fun onError(message: String) {
        val clean = message.trim()
        if (clean.isNotEmpty()) {
            mainHandler.post { onError?.invoke(clean) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal class InteractiveWebPageView(
    context: Context,
    fullScreen: Boolean,
    cornerRadiusPx: Float
) : WebView(context) {
    val bridge = InteractiveUiJsBridge(context) { AppToastHelper.showToast(it) }
    var onLoadFailure: ((String) -> Unit)? = null
    var onRendererExit: (() -> Unit)? = null
    var onPageVisible: (() -> Unit)? = null

    init {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        if (cornerRadiusPx > 0f) {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }
        isVerticalScrollBarEnabled = fullScreen
        isHorizontalScrollBarEnabled = false
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = false
            useWideViewPort = true
            builtInZoomControls = fullScreen
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            allowContentAccess = false
        }
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun onPageCommitVisible(view: WebView, url: String?) {
                notifyPageVisible()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (onPageVisible == null) return
                view.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        notifyPageVisible()
                    }
                })
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) reportLoadFailure(error.description)
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame) reportLoadFailure("HTTP ${response.statusCode}")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                ChatWebViewCache.onRendererGone(view)
                onRendererExit?.invoke()
                return true
            }
        }
        addJavascriptInterface(bridge, "antiGemini")
    }

    private fun notifyPageVisible() {
        val callback = onPageVisible
        onPageVisible = null
        callback?.invoke()
    }

    private fun reportLoadFailure(detail: CharSequence) {
        onLoadFailure?.invoke(context.getString(R.string.interactive_ui_view_load_error, detail))
    }
}
