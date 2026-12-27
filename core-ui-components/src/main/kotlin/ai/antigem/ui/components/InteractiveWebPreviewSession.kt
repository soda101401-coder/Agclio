package ai.antigem.ui.components

import android.content.Context
import android.view.ViewGroup
import android.widget.FrameLayout

/** One document and one WebView shared by the inline and fullscreen hosts. */
internal class InteractiveWebPreviewSession(
    private val context: Context,
    private val cache: ChatWebViewCache?,
    private val slot: String?
) {
    private val owner = Any()
    private var page: InteractiveWebPageView? = null
    var fullscreen = false

    fun attach(host: FrameLayout, fill: Boolean): InteractiveWebPageView? {
        if (fullscreen != fill) return null
        val view = page?.takeUnless { it.rendererGone } ?: obtain().also { page = it }
        if (view.parent !== host) {
            view.clearHostCallbacks()
            (view.parent as? ViewGroup)?.removeView(view)
            host.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        return view
    }

    fun detach(host: FrameLayout) {
        val view = page ?: return
        if (view.parent !== host) return
        view.clearHostCallbacks()
        host.removeView(view)
    }

    fun forgetDead(view: InteractiveWebPageView) {
        if (page === view) page = null
    }

    fun visiblePage(): PreviewWebView? = page?.takeIf {
        fullscreen && it.documentVisible && !it.rendererGone && it.isAttachedToWindow
    }

    fun close() {
        val view = page ?: return
        page = null
        view.clearHostCallbacks()
        (view.parent as? ViewGroup)?.removeView(view)
        if (cache != null && slot != null) cache.release(slot, view, owner)
        else ChatWebViewCache.destroyView(view)
    }

    private fun obtain(): InteractiveWebPageView {
        ChatWebViewCache.ensureWholeDocumentDrawEnabled()
        return if (cache != null && slot != null) {
            cache.obtain(slot, owner) { InteractiveWebPageView(context) } as InteractiveWebPageView
        } else {
            InteractiveWebPageView(context)
        }
    }
}
