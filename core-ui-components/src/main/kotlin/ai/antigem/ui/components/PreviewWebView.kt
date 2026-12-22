package ai.antigem.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/** Shared rendering and main-frame lifecycle for chat documents and development URLs. */
@SuppressLint("SetJavaScriptEnabled")
open class PreviewWebView(context: Context) : WebView(context) {
    var onNavigationStarted: ((String) -> Unit)? = null
    var onNavigationFinished: ((String) -> Unit)? = null
    var onPageVisible: (() -> Unit)? = null
    var onLoadFailure: ((String) -> Unit)? = null
    var onRendererExit: (() -> Unit)? = null

    var documentVisible = false
        private set
    var rendererGone = false
        private set
    private var documentKey: String? = null
    private var navigationRevision = 0L
    private var navigationFailed = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                startNavigation()
                onNavigationStarted?.invoke(url.orEmpty())
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                reportVisible(navigationRevision)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!documentVisible) {
                    val revision = navigationRevision
                    postVisualStateCallback(revision, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            reportVisible(requestId)
                        }
                    })
                }
                onNavigationFinished?.invoke(url.orEmpty())
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) reportLoadFailure(error.description.toString())
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame) reportLoadFailure("HTTP ${response.statusCode}")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                rendererGone = true
                val callback = onRendererExit
                ChatWebViewCache.onRendererGone(view)
                callback?.invoke()
                return true
            }
        }
    }

    fun loadDocument(key: String, baseUrl: String, html: String) {
        if (rendererGone || key == documentKey) return
        documentKey = key
        startNavigation()
        loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
    }

    fun openPreviewUrl(url: String) {
        if (rendererGone || url.isBlank()) return
        documentKey = null
        startNavigation()
        loadUrl(url)
    }

    fun reloadPreview(): Boolean {
        if (rendererGone || url.isNullOrBlank()) return false
        startNavigation()
        reload()
        return true
    }

    protected open fun onDocumentVisible() = Unit

    private fun startNavigation() {
        navigationRevision++
        documentVisible = false
        navigationFailed = false
    }

    private fun reportLoadFailure(error: String) {
        navigationFailed = true
        documentVisible = false
        onLoadFailure?.invoke(error)
    }

    private fun reportVisible(revision: Long) {
        if (rendererGone || navigationFailed || documentVisible || revision != navigationRevision) return
        documentVisible = true
        onDocumentVisible()
        onPageVisible?.invoke()
    }
}
