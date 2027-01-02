package com.agclio.ui.components

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Collections
import java.util.WeakHashMap

/** The web view cache of the chat on screen; null outside a chat (web views are then built and destroyed as usual). */
val LocalChatWebViewCache = staticCompositionLocalOf<ChatWebViewCache?> { null }

/** The feed key of the chat item being drawn; web views inside it are kept under this key. Null: not kept. */
val LocalWebViewSlot = staticCompositionLocalOf<String?> { null }

/**
 * Keeps the web views of one chat's blocks (Mermaid, STEM blocks, interactive apps) alive while that chat is open, so
 * a block scrolled away and back doesn't build, load and draw its page again. A block's view is parked (paused, off
 * screen) when it scrolls away and handed back when it returns.
 *
 * So it can't run the phone out of memory: at most [MAX_PARKED] views are parked (the least recently seen go first);
 * every parked view is let go when Android says memory is low, or before a new view is built while memory is low; a
 * view whose renderer died is dropped (and built again if it is on screen) instead of crashing the app. Everything is
 * destroyed by [close], when the chat is left.
 *
 * Main thread only.
 */
class ChatWebViewCache(context: Context) {
    private class Entry(val view: WebView, var owner: Any?, var interacted: Boolean = false) {
        /** On screen (owned by a build of its block); null owner: parked. */
        val inUse get() = owner != null
    }

    private val appContext = context.applicationContext
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    /** Access order: the first entries are the least recently seen. */
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    internal val previewFiles = PreviewFileSource()
    private val previewReloads = HashMap<String, Int>()

    /** Last page height (dp) of each block, so a block comes back at its size (kept even after its view is let go). */
    private val heights = HashMap<String, Int>()
    private val expandedPreviews = HashSet<String>()

    /** Bumped when a slot's view died while on screen: the block builds a new one. */
    private val generations = mutableStateMapOf<String, Int>()
    private var closed = false

    private val memoryCallbacks = object : ComponentCallbacks2 {
        @Suppress("DEPRECATION")
        override fun onTrimMemory(level: Int) {
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> dropParked(0)
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> dropParked(MAX_PASSIVE_PARKED)
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> dropParked(0)
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> dropParked(MAX_PARKED / 2)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = dropParked(0)

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    init {
        appContext.registerComponentCallbacks(memoryCallbacks)
    }

    /**
     * The kept view of [slot] for [owner] (one build of the block), or a new one from [create] (kept under [slot]).
     * Only a released, detached view can be handed to another host. A still-owned view may have a temporarily
     * detached Android window during navigation; that is not a cache release.
     */
    fun obtain(slot: String, owner: Any, create: () -> WebView): WebView {
        val entry = entries[slot]
        if (entry != null && !entry.inUse && entry.view.parent == null) {
            entry.owner = owner
            entry.view.onResume()
            return entry.view
        }
        // the slot's view is already on screen (should not happen): a view of its own, not kept
        if (entry != null || closed) {
            val view = create()
            return view
        }
        if (isMemoryLow()) dropParked(0)
        val view = create()
        entries[slot] = Entry(view, owner)
        owners[view] = this
        return view
    }

    /**
     * [owner]'s build of the block of [slot] is gone: its view is paused and parked (or destroyed if it isn't the kept
     * one). Ignored when another build has taken the view since.
     */
    fun release(slot: String, view: WebView, owner: Any) {
        val entry = entries[slot]
        if (closed || entry == null || entry.view !== view) {
            destroyView(view)
            return
        }
        if (entry.owner !== owner) {
            return
        }
        entry.owner = null
        runCatching { view.onPause() }
        dropParked(if (isMemoryLow()) 0 else MAX_PARKED)
    }

    fun markInteracted(slot: String, view: WebView) {
        entries[slot]?.takeIf { it.view === view }?.interacted = true
    }

    fun previewReloadRevision(slot: String): Int = previewReloads[slot] ?: 0
    fun setPreviewReloadRevision(slot: String, revision: Int) { previewReloads[slot] = revision }

    fun isPreviewExpanded(slot: String): Boolean = slot in expandedPreviews
    fun markPreviewExpanded(slot: String) { expandedPreviews.add(slot) }

    fun height(slot: String): Int? = heights[slot]

    fun setHeight(slot: String, dp: Int) {
        heights[slot] = dp
    }

    /** Read in composition: changes when the slot's view must be built again. */
    fun generation(slot: String): Int = generations[slot] ?: 0

    /** Destroys every view; called when the chat is left. */
    fun close() {
        if (closed) return
        closed = true
        previewFiles.close()
        previewReloads.clear()
        runCatching { appContext.unregisterComponentCallbacks(memoryCallbacks) }
        // Active Compose hosts release their child in onRelease; never tear down a mounted owner here.
        entries.values.filterNot { it.inUse }.forEach { destroyView(it.view) }
        entries.clear()
        heights.clear()
        expandedPreviews.clear()
    }

    /** Lets go of the least recently seen parked views until at most [keep] are parked. */
    private fun dropParked(keep: Int) {
        // Passive preview pages can be rebuilt; a page actually used by the user gets priority.
        var parked = entries.values.count { !it.inUse }
        var passive = entries.values.count { !it.inUse && !it.interacted }
        val passiveLimit = minOf(keep, MAX_PASSIVE_PARKED)
        val passiveIter = entries.values.iterator()
        while (passiveIter.hasNext() && (parked > keep || passive > passiveLimit)) {
            val entry = passiveIter.next()
            if (entry.inUse || entry.interacted) continue
            passiveIter.remove()
            destroyView(entry.view)
            parked--
            passive--
        }
        val iter = entries.values.iterator()
        while (iter.hasNext() && parked > keep) {
            val entry = iter.next()
            if (entry.inUse) continue
            iter.remove()
            destroyView(entry.view)
            parked--
        }
    }

    private fun dropDead(view: WebView) {
        val slot = entries.entries.firstOrNull { it.value.view === view }?.key
        if (slot != null) {
            val entry = entries.remove(slot)
            if (entry?.inUse == true) generations[slot] = generation(slot) + 1
        }
        destroyView(view, rendererAlive = false)
    }

    private fun isMemoryLow(): Boolean {
        val am = activityManager ?: return false
        return runCatching { ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.lowMemory }.getOrDefault(false)
    }

    companion object {
        /** Parked (off screen) views kept per chat. */
        const val MAX_PARKED = 6
        const val MAX_PASSIVE_PARKED = 2

        private val owners = WeakHashMap<WebView, ChatWebViewCache>()
        private val destroyed: MutableSet<WebView> = Collections.newSetFromMap(WeakHashMap())

        /**
         * Call from a WebViewClient's onRenderProcessGone (and return true there): the view can't be used again, so it
         * is taken off screen and destroyed; a kept block on screen builds a new one.
         */
        fun onRendererGone(view: WebView) {
            val owner = owners[view]
            if (owner != null) owner.dropDead(view) else destroyView(view, rendererAlive = false)
        }

        /** Takes [view] off screen and destroys it, once. */
        fun destroyView(view: WebView, rendererAlive: Boolean = true) {
            if (!destroyed.add(view)) return
            owners.remove(view)
            (view as? PreviewWebView)?.releaseCallbacks()
            runCatching {
                (view.parent as? ViewGroup)?.removeView(view)
                if (rendererAlive) {
                    view.stopLoading()
                    view.loadUrl("about:blank")
                }
                view.destroy()
            }
        }
    }
}

/** Compose owns this stable AndroidView root; the application owns its WebView child. */
class PreviewWebViewHost(context: Context, webView: WebView? = null) : FrameLayout(context) {
    init { webView?.let { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) } }

    // The view can already have died or moved to a new host. Keep no reference to a detached child.
    fun mountedWebView(): WebView? = getChildAt(0) as? WebView

    fun releaseWebView(): WebView? = mountedWebView()?.also { removeView(it) }
}

/**
 * A web view that, inside a chat block, is kept alive while the chat is open ([ChatWebViewCache]); [part] names it
 * within its block. With [keep] false or outside a chat it is an ordinary web view, destroyed when it leaves.
 * [update] runs again on every view handed back, so it must bind callbacks and load only when the page changed.
 */
@Composable
fun KeptWebView(
    part: String,
    factory: (Context) -> WebView,
    modifier: Modifier = Modifier,
    keep: Boolean = true,
    update: (WebView) -> Unit = {}
) {
    val cache = LocalChatWebViewCache.current
    val item = LocalWebViewSlot.current
    val window = LocalChatPreviewWindow.current?.value ?: ChatPreviewWindow.Unrestricted
    var hasMounted by remember(cache, item, part) { mutableStateOf(false) }
    val mount = window.mount || (window.visible && hasMounted)
    SideEffect { if (hasMounted != mount) hasMounted = mount }
    if (!mount) {
        Box(modifier)
        return
    }
    if (!keep || cache == null || item == null) {
        AndroidView(
            factory = { ctx ->
                PreviewWebViewHost(ctx, factory(ctx))
            },
            update = { host -> host.mountedWebView()?.let(update) },
            onRelease = { host -> host.releaseWebView()?.let { ChatWebViewCache.destroyView(it) } },
            modifier = modifier
        )
        return
    }
    val slot = "$item/$part"
    key(cache, slot, cache.generation(slot)) {
        // this build of the block: a release from an older build (put aside by Compose) can't park our view
        val owner = remember { Any() }
        AndroidView(
            factory = { ctx ->
                PreviewWebViewHost(ctx, cache.obtain(slot, owner) { factory(ctx) })
            },
            update = { host -> host.mountedWebView()?.let(update) },
            onRelease = { host -> host.releaseWebView()?.let { cache.release(slot, it, owner) } },
            modifier = modifier
        )
    }
}

/** The kept slot of [part] in the chat block being drawn, or null outside a chat. */
@Composable
fun keptWebViewSlot(part: String): String? = LocalWebViewSlot.current?.let { "$it/$part" }
