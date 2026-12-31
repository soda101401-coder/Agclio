package com.agclio.ui.components

import android.content.Context
import android.view.ViewGroup
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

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
            view.onResume()
        }
        if (fill) markUsed()
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) markUsed()
            false
        }
        return view
    }

    fun detach(host: FrameLayout) {
        val view = page ?: return
        if (view.parent !== host) return
        view.clearHostCallbacks()
        view.setOnTouchListener(null)
        host.removeView(view)
        if (!view.rendererGone) view.onPause()
    }

    fun markUsed() {
        val view = page ?: return
        if (cache != null && slot != null) cache.markInteracted(slot, view)
    }

    /** The lazy item is outside the viewport, not being transferred to its fullscreen host. */
    fun parkInlineIfDetached() {
        val view = page ?: return
        if (fullscreen || view.parent != null || cache == null || slot == null) return
        page = null
        cache.release(slot, view, owner)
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
        view.setOnTouchListener(null)
        (view.parent as? ViewGroup)?.removeView(view)
        if (cache != null && slot != null) cache.release(slot, view, owner)
        else ChatWebViewCache.destroyView(view)
    }

    private fun obtain(): InteractiveWebPageView {
        return if (cache != null && slot != null) {
            cache.obtain(slot, owner) { InteractiveWebPageView(context) } as InteractiveWebPageView
        } else {
            InteractiveWebPageView(context)
        }
    }
}


/**
 * A session can move its native child between two different Compose owners. Once a
 * slot has mounted, keep its AndroidView root in that owner until the slot really
 * leaves composition. Inactive, offscreen and failed documents detach only the
 * WebView child, never replace the measured holder with another layout node.
 */
@Composable
internal fun InteractivePreviewNativeHost(
    session: InteractiveWebPreviewSession,
    fill: Boolean,
    active: Boolean,
    modifier: Modifier,
    parkWhenInactive: Boolean = false,
    updatePage: (InteractiveWebPageView) -> Unit,
) {
    var hasHosted by remember(session) { mutableStateOf(false) }
    SideEffect { if (active && !hasHosted) hasHosted = true }
    if (active || hasHosted) {
        key(session) {
            AndroidView(
                factory = { PreviewWebViewHost(it) },
                onRelease = session::detach,
                update = { host ->
                    if (active) {
                        session.attach(host, fill)?.let(updatePage)
                    } else {
                        session.detach(host)
                        if (parkWhenInactive) session.parkInlineIfDetached()
                    }
                },
                modifier = modifier,
            )
        }
    } else {
        // No Android interop or WebView construction for a never-mounted placeholder.
        Box(modifier)
    }
}
