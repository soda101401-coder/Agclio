package com.agclio.ui.components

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
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/** Shared rendering and main-frame lifecycle for chat documents and development URLs. */
@SuppressLint("SetJavaScriptEnabled")
open class PreviewWebView(context: Context, profileName: String? = null) : WebView(context) {
    var onNavigationStarted: ((String) -> Unit)? = null
    var onNavigationFinished: ((String) -> Unit)? = null
    var onPageVisible: (() -> Unit)? = null
    var onLoadFailure: ((String) -> Unit)? = null
    var onRendererExit: (() -> Unit)? = null
    @Volatile
    var onInterceptRequest: ((WebView, WebResourceRequest) -> WebResourceResponse?)? = null

    var documentVisible = false
        private set
    var rendererGone = false
        private set
    private var documentKey: String? = null
    private var navigationRevision = 0L
    private var navigationFailed = false
    private var released = false

    init {
        if (profileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(this, profileName)
        }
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
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return onInterceptRequest?.invoke(view, request) ?: super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (released || rendererGone) return
                startNavigation()
                onNavigationStarted?.invoke(url.orEmpty())
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                reportVisible(navigationRevision)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (released || rendererGone) return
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
                if (released || rendererGone) return true
                rendererGone = true
                val callback = onRendererExit
                ChatWebViewCache.onRendererGone(view)
                callback?.invoke()
                return true
            }
        }
    }

    fun loadDocument(key: String, baseUrl: String, html: String, forceReload: Boolean = false) {
        if (released || rendererGone || (!forceReload && key == documentKey)) return
        documentKey = key
        startNavigation()
        loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
    }

    fun openPreviewUrl(url: String) {
        if (released || rendererGone || url.isBlank()) return
        documentKey = null
        startNavigation()
        loadUrl(url)
    }

    fun reloadPreview(): Boolean {
        if (released || rendererGone || url.isNullOrBlank()) return false
        startNavigation()
        reload()
        return true
    }

    protected open fun onDocumentVisible() = Unit

    internal fun releaseCallbacks() {
        released = true
        onNavigationStarted = null
        onNavigationFinished = null
        onPageVisible = null
        onLoadFailure = null
        onRendererExit = null
        onInterceptRequest = null
        onPreviewReleased()
    }

    protected open fun onPreviewReleased() = Unit

    private fun startNavigation() {
        navigationRevision++
        documentVisible = false
        navigationFailed = false
    }

    private fun reportLoadFailure(error: String) {
        if (released || rendererGone) return
        navigationFailed = true
        documentVisible = false
        onLoadFailure?.invoke(error)
    }

    private fun reportVisible(revision: Long) {
        if (released || rendererGone || navigationFailed || documentVisible || revision != navigationRevision) return
        documentVisible = true
        onDocumentVisible()
        onPageVisible?.invoke()
    }
}
