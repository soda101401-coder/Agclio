
package com.agclio.data.automation

import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** One traversal. Only aggregate timings and counts leave this reader. */
internal class AndroidUiTreeRead {
    private val start = System.nanoTime()
    private var rootsEnd = start
    private var walkEnd = start
    private var childNs = 0L
    private var childCalls = 0
    private var siblingHints = 0

    fun activeRoot(service: AutomationAccessibilityService): AccessibilityNodeInfo? =
        root(service, PREFETCH)

    fun rootsReady() {
        rootsEnd = System.nanoTime()
    }

    fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? {
        val flags = childPrefetch(index, node.childCount)
        if (flags != PREFETCH) siblingHints++
        val before = System.nanoTime()
        val child = node.getChild(index, flags)
        childNs += System.nanoTime() - before
        childCalls++
        return child
    }

    fun walkFinished() {
        walkEnd = System.nanoTime()
    }

    fun report(rows: Int, truncated: Boolean, displayId: Int = Display.DEFAULT_DISPLAY) {
        val end = System.nanoTime()
        Log.d("AndroidPhoneHost", "treeMs=${(end - start) / 1_000_000} rootsMs=${(rootsEnd - start) / 1_000_000} " +
            "childrenMs=${childNs / 1_000_000} walkOtherMs=${(walkEnd - rootsEnd - childNs) / 1_000_000} " +
            "finishMs=${(end - walkEnd) / 1_000_000} childCalls=$childCalls siblingHints=$siblingHints " +
            "rows=$rows truncated=$truncated display=$displayId")
    }

    companion object {
        /** getRootInActiveWindow may refer to ANY logical display. All current phone tools
         * (including coordinates and screenshots) use the default display only. */
        fun root(service: AutomationAccessibilityService, prefetch: Int = 0): AccessibilityNodeInfo? =
            withMainWindows(service) { windows ->
                val active = windows.firstOrNull { it.isActive } ?: windows.firstOrNull { it.isFocused }
                active?.getRoot(prefetch)
            }

        fun <T> withMainWindows(service: AutomationAccessibilityService, block: (List<AccessibilityWindowInfo>) -> T): T =
            withDisplayWindowScope(service.windows, Display.DEFAULT_DISPLAY, { it.displayId },
                { @Suppress("DEPRECATION") it.recycle() }, block)

        fun ownsElement(service: AutomationAccessibilityService, node: AccessibilityNodeInfo): Boolean =
            withMainWindows(service) { windows -> windows.any { it.id == node.windowId } }

        // Keep Android's hybrid order, but return each bounded batch with the requested node
        // before the next getChild can interrupt prefetch. No application-level node cache.
        const val PREFETCH = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID or
            AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE

        // A parent at the edge of a framework batch may have no children cached. On the
        // first child miss, ask for the group once. Android includes the parent and
        // fetches siblings before descendants, so skip groups that exceed one batch.
        fun childPrefetch(index: Int, childCount: Int): Int =
            if (index == 0 && childCount in 2 until AccessibilityNodeInfo.MAX_NUMBER_OF_PREFETCHED_NODES)
                PREFETCH or AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS
            else PREFETCH
    }
}

/** Filter before any content read and release every window, including rejected ones. */
internal inline fun <W, T> withDisplayWindowScope(
    windows: List<W>,
    display: Int,
    displayOf: (W) -> Int,
    release: (W) -> Unit,
    block: (List<W>) -> T,
): T = try {
    block(windows.filter { displayOf(it) == display })
} finally {
    windows.forEach(release)
}
