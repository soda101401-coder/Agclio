package com.agclio.ui.components

import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * For specialized WebViews that need their own navigation client. The owner must detach its
 * published reference on loss and must retire the client before an ordinary release.
 *
 * Android can send renderer-exit notifications for several WebViews in the same process; only the
 * supplied dead child is removed. Neither its containing AndroidView nor a new renderer is touched.
 */
open class RendererSafeWebViewClient(
    private val onRendererLost: (WebView) -> Unit,
) : WebViewClient() {
    private val lifecycle = WebViewRendererLifecycle()
    val isActive: Boolean get() = lifecycle.isActive

    fun retire() = lifecycle.retire()

    final override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
        lifecycle.onRendererExit(
            dispose = { ChatWebViewCache.onRendererGone(view) },
            report = { onRendererLost(view) },
        )
}
