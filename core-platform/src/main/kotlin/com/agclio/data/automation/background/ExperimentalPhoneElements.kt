package com.agclio.data.automation.background

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AndroidUiTreeRead
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.UiSnapshot
import com.agclio.data.automation.compactRow
import org.json.JSONObject

/** Element IDs belong to exactly one experimental display generation and authenticated turn. */
internal class ExperimentalPhoneElements(
    val owner: ExperimentalPhoneOwner, val scope: ExperimentalPhoneSession.Scope,
) {
    private val elements = LinkedHashMap<String, AccessibilityNodeInfo>()
    private var previous: UiSnapshot? = null
    private companion object { val sequence = java.util.concurrent.atomic.AtomicLong() }

    fun read(root: AccessibilityNodeInfo, args: JSONObject): String = read(listOf(root), args)

    fun read(roots: List<AccessibilityNodeInfo>, args: JSONObject): String {
        require(roots.isNotEmpty()) { "No readable independent-display window." }
        val old = previous
        elements.clear()
        previous = null
        val filter = args.optString("filter").ifBlank { null }
        val compact = args.optBoolean("compact") || args.optString("since_snapshot").isNotBlank()
        val bounds = args.optBoolean("include_bounds")
        val max = args.optInt("max_elements", if (compact) 120 else 300).coerceIn(10, 2000)
        val rows = linkedMapOf<String, String>()
        var truncated = false
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo, window: Int, depth: Int) {
            if (!node.isVisibleToUser || node.windowId != window) return
            val sensitive = node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType)
            val label = if (sensitive) "" else node.text?.toString()?.trim().orEmpty()
            val desc = if (sensitive) "" else node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (sensitive) "" else node.hintText?.toString()?.trim().orEmpty()
            val resourceId = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
            val relevant = node.isClickable || node.isLongClickable || node.isEditable || node.isScrollable ||
                node.isCheckable || label.isNotEmpty() || desc.isNotEmpty()
            if (relevant && (filter == null || listOf(label, desc, hint, resourceId).any { it.contains(filter, true) })) {
                if (rows.size >= max) { truncated = true; return }
                val id = "bg${scope.generation}e${sequence.incrementAndGet()}"
                elements[id] = node
                node.getBoundsInScreen(rect)
                rows[id] = (if (compact) "" else "  ".repeat(depth)) +
                    compactRow(node, rect, label, desc, hint, resourceId, bounds || !compact)
            }
            for (i in 0 until node.childCount) {
                if (truncated) return
                node.getChild(i, AndroidUiTreeRead.PREFETCH)?.let { walk(it, window, depth + 1) }
            }
        }
        roots.forEach { walk(it, it.windowId, 0) }
        val root = roots.first()
        val rootScopes = roots.joinToString(":") { UiSnapshot.scope(it.windowId, it.packageName?.toString().orEmpty(), filter, max, bounds) }
        val snapshot = UiSnapshot.capture(
            "${scope.displayId}:${scope.generation}:$rootScopes",
            rows, truncated,
        )
        previous = snapshot
        return "Experimental display #${scope.displayId}: ${root.packageName}\n" +
            snapshot.render(rows, old, args.optString("since_snapshot"))
    }

    fun find(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        elements[id]?.takeIf {
            it.refresh() && it.isVisibleToUser && it.windowId == root.windowId
        }
}
