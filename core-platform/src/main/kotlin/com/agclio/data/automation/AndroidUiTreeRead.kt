
package com.agclio.data.automation

import android.accessibilityservice.AccessibilityServiceInfo
import android.util.Log
import org.json.JSONObject
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.StateFlow

/** One traversal. Only aggregate timings and counts leave this reader. */
internal class AndroidUiTreeRead(
    private val profile: String = "",
    private val changes: StateFlow<Long>? = null,
) {
    init {
        require(profile.isEmpty() || profile == "hybrid" || profile == "siblings" || profile == "important") { "Unknown tree profile." }
    }

    private val compareSiblings = profile == "siblings"
    private val initialEvent = changes?.value
    private val start = System.nanoTime()
    private var rootsEnd = start
    private var walkEnd = start
    private var childNs = 0L
    private var childCalls = 0
    private var siblingHints = 0
    private var siblingNs = 0L
    private var slowChildren = 0
    private var maxChildNs = 0L

    fun activeRoot(service: AutomationAccessibilityService): AccessibilityNodeInfo? =
        root(service, PREFETCH)

    fun rootsReady() {
        rootsEnd = System.nanoTime()
    }

    fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? {
        // The ordinary walk never needs another childCount lookup or sibling enumeration.
        val flags = if (compareSiblings) childPrefetch(index, node.childCount) else PREFETCH
        val before = System.nanoTime()
        val child = node.getChild(index, flags)
        val elapsed = System.nanoTime() - before
        childNs += elapsed
        if (elapsed >= 1_000_000L) slowChildren++
        if (elapsed > maxChildNs) maxChildNs = elapsed
        if (flags != PREFETCH) {
            siblingHints++
            siblingNs += elapsed
        }
        childCalls++
        return child
    }

    fun walkFinished() {
        walkEnd = System.nanoTime()
    }

    fun finish(
        body: String, rows: Int, truncated: Boolean, displayId: Int = Display.DEFAULT_DISPLAY,
        cacheHit: Boolean = false, filterFastPath: Boolean = false,
    ): String {
        val end = System.nanoTime()
        val events = if (initialEvent == null || changes == null) "" else " events=${changes.value - initialEvent}"
        val cached = if (cacheHit) " cacheHit=true" else ""
        val fastFilter = if (filterFastPath) " filterFastPath=true" else ""
        val stats = "treeMs=${(end - start) / 1_000_000} rootsMs=${(rootsEnd - start) / 1_000_000} " +
            "childrenMs=${childNs / 1_000_000} walkOtherMs=${(walkEnd - rootsEnd - childNs) / 1_000_000} " +
            "finishMs=${(end - walkEnd) / 1_000_000} childCalls=$childCalls childGe1ms=$slowChildren " +
            "maxChildUs=${maxChildNs / 1_000} siblingHints=$siblingHints siblingMs=${siblingNs / 1_000_000} " +
            "rows=$rows truncated=$truncated display=$displayId$events$cached$fastFilter"
        Log.d("AndroidPhoneHost", stats)
        return receipt(body, stats)
    }

    internal fun receipt(body: String, stats: String): String =
        if (profile.isEmpty()) body else "${body.trimEnd('\n')}\nTreeProfile $profile $stats\n"

    // Only the per-request comparison reproduces d1f921f50. The framework fetches
    // parents and siblings before descendants, consuming the same limited batch.
    internal fun childPrefetch(index: Int, childCount: Int): Int =
        if (compareSiblings && index == 0 && childCount in 2 until AccessibilityNodeInfo.MAX_NUMBER_OF_PREFETCHED_NODES)
            PREFETCH or AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS
        else PREFETCH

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

// Keep the frequent path on the XML default. Updating serviceInfo flushes Android's node cache.
internal fun needsFullViews(args: JSONObject): Boolean {
    val compact = args.optBoolean("compact") || args.optString("since_snapshot").isNotBlank()
    val plain = compact && !args.optBoolean("include_bounds") && !args.optBoolean("all_windows") &&
        args.optString("filter").isBlank()
    val profile = args.optString("tree_profile")
    require(profile != "important" || plain) { "The important profile requires an unfiltered compact tree." }
    return !plain || profile == "hybrid" || profile == "siblings"
}

internal fun <T> withTreeProfile(service: AutomationAccessibilityService, args: JSONObject, read: () -> T): T =
    if (needsFullViews(args)) withFullViews(service, read) else read()

// AutomationControl serializes both displays. Restore on errors, disconnect and cancellation.
internal inline fun <T> withFullViews(service: AutomationAccessibilityService, read: () -> T): T {
    val info = checkNotNull(service.serviceInfo) { "Accessibility service disconnected." }
    return withExpandedFlags(info.flags, { flags ->
        info.flags = flags
        service.serviceInfo = info
    }, read)
}

internal inline fun <T> withExpandedFlags(flags: Int, update: (Int) -> Unit, read: () -> T): T {
    val expanded = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    if (expanded == flags) return read()
    return try {
        update(expanded)
        read()
    } finally {
        update(flags)
    }
}
