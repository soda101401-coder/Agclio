package com.agclio.data.automation

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/** One traversal. Only aggregate timings and counts leave this reader. */
internal class AndroidUiTreeRead {
    private val start = System.nanoTime()
    private var rootsEnd = start
    private var walkEnd = start
    private var childNs = 0L
    private var childCalls = 0

    fun activeRoot(service: AutomationAccessibilityService): AccessibilityNodeInfo? =
        service.getRootInActiveWindow(PREFETCH)

    fun rootsReady() {
        rootsEnd = System.nanoTime()
    }

    fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? {
        val before = System.nanoTime()
        val child = node.getChild(index, PREFETCH)
        childNs += System.nanoTime() - before
        childCalls++
        return child
    }

    fun walkFinished() {
        walkEnd = System.nanoTime()
    }

    fun report(rows: Int, truncated: Boolean) {
        val end = System.nanoTime()
        Log.d("AndroidPhoneHost", "treeMs=${(end - start) / 1_000_000} rootsMs=${(rootsEnd - start) / 1_000_000} " +
            "childrenMs=${childNs / 1_000_000} walkOtherMs=${(walkEnd - rootsEnd - childNs) / 1_000_000} " +
            "finishMs=${(end - walkEnd) / 1_000_000} childCalls=$childCalls rows=$rows truncated=$truncated")
    }

    private companion object {
        // Keep Android's hybrid order, but return each bounded batch with the requested node
        // before the next getChild can interrupt prefetch. No application-level node cache.
        const val PREFETCH = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID or
            AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE
    }
}
