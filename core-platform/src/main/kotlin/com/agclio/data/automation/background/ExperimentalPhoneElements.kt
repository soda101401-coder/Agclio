package com.agclio.data.automation.background

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AndroidUiBatch
import com.agclio.data.automation.AndroidUiTreeRead
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.GuiBatchStop
import com.agclio.data.automation.PhoneRefusal
import com.agclio.data.automation.UiSnapshot
import com.agclio.data.automation.refusalMessage
import com.agclio.data.automation.buttonLabel
import com.agclio.data.automation.canLabelFromChild
import com.agclio.data.automation.compactRow
import com.agclio.data.automation.isUiRow
import com.agclio.data.automation.matchesUiFilter
import org.json.JSONObject

/** Element IDs belong to exactly one experimental display generation and authenticated turn. */
internal class ExperimentalPhoneElements(
    val owner: ExperimentalPhoneOwner, val scope: ExperimentalPhoneSession.Scope, val epoch: Long,
) {
    private var elements = linkedMapOf<String, AccessibilityNodeInfo>()
    private var previous: UiSnapshot? = null
    private var previousCompact: Boolean = false
    private companion object {
        val sequence = java.util.concurrent.atomic.AtomicLong()
    }

    fun snapshotScope(base: String, compact: Boolean = true, allWindows: Boolean = false) =
        "${scope.displayId}:${scope.generation}:$compact:$allWindows:$base"

    fun clear() {
        elements.clear()
        previous = null
        previousCompact = false
    }

    fun setText(
        node: AccessibilityNodeInfo, text: String, append: Boolean, submit: Boolean, checkActive: () -> Unit,
    ): Boolean {
        if (!node.isEnabled || !node.isEditable || !ownsSafeNode(node)) return false
        val existing = if (append && !node.isShowingHintText) node.text?.toString().orEmpty() else ""
        val accepted = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
        })
        if (accepted && submit) {
            checkActive()
            if (!node.refresh() || !node.isEnabled || !node.isEditable || !ownsSafeNode(node) ||
                !node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                throw GuiBatchStop("Text was set. Inspect the editor to verify submission.")
            }
        }
        return accepted
    }

    fun batch(service: AutomationAccessibilityService, args: JSONObject, valid: () -> Boolean): AndroidUiBatch {
        val snapshot = previous ?: throw GuiBatchStop("Read a compact snapshot on this display first.")
        return AndroidUiBatch(service, epoch, args, snapshot, valid, { id ->
            elements[id]?.takeIf { it.refresh() && ownsSafeNode(it) }
        }, this) { getRoot ->
            val timing = AndroidUiTreeRead()
            readback(getRoot(), timing)
        }
    }

    fun ownsSafeNode(node: AccessibilityNodeInfo) =
        !node.isPassword && !AutomationEditor.isSensitiveInputType(node.inputType) &&
            ExperimentalPhoneWindows.owns(node, scope.displayId)

    fun readback(root: AccessibilityNodeInfo, timing: AndroidUiTreeRead, since: String? = null): String =
        read(listOf(root), JSONObject().put("compact", true).put("since_snapshot", since ?: previous?.token.orEmpty()), timing)

    fun read(roots: List<AccessibilityNodeInfo>, args: JSONObject, timing: AndroidUiTreeRead): String {
        timing.rootsReady()
        require(roots.isNotEmpty()) { "No readable independent-display window." }
        val old = previous
        clear()
        val filter = args.optString("filter").ifBlank { null }
        val compact = args.optBoolean("compact") || args.optString("since_snapshot").isNotBlank()
        val bounds = args.optBoolean("include_bounds")
        val max = args.optInt("max_elements", if (compact) 120 else 300).coerceIn(10, 2000)
        val next = linkedMapOf<String, AccessibilityNodeInfo>()
        val rows = linkedMapOf<String, String>()
        var truncated = false
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo, window: Int, depth: Int) {
            if (!node.isVisibleToUser || node.windowId != window) return
            val sensitive = node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType)
            val label = if (sensitive) "" else node.text?.toString()?.trim().orEmpty()
            val desc = if (sensitive) "" else node.contentDescription?.toString()?.trim().orEmpty()
            val relevant = isUiRow(node, label, desc)
            val hint = if (relevant && !sensitive) node.hintText?.toString()?.trim().orEmpty() else ""
            val resourceId = if (relevant) node.viewIdResourceName?.substringAfter(":id/").orEmpty() else ""
            val emit = relevant && matchesUiFilter(filter, label, desc, hint, resourceId)
            if (emit && rows.size >= max) { truncated = true; return }
            val inspectChild = emit && compact && filter == null && !bounds && canLabelFromChild(node)
            val single = if (inspectChild) timing.child(node, 0) else null
            val folded = if (inspectChild) buttonLabel(node, single) else null
            if (emit) {
                val id = "bg${scope.generation}e${sequence.incrementAndGet()}"
                next[id] = node
                node.getBoundsInScreen(rect)
                val row = compactRow(node, rect, folded ?: label, desc, hint, resourceId, bounds || !compact)
                rows[id] = if (compact) row else "  ".repeat(depth) + row
            }
            if (inspectChild) {
                if (folded == null && single != null) walk(single, window, depth + 1)
                return
            }
            for (i in 0 until node.childCount) {
                if (truncated) return
                timing.child(node, i)?.let { walk(it, window, depth + 1) }
            }
        }
        roots.forEach { walk(it, it.windowId, 0) }
        timing.walkFinished()
        val root = roots.first()
        val rootScopes = roots.joinToString(":") { UiSnapshot.scope(it.windowId, it.packageName?.toString().orEmpty(), filter, max, bounds) }
        val snapshot = UiSnapshot.capture(
            snapshotScope(rootScopes, compact, args.optBoolean("all_windows")),
            rows, truncated,
            includeBounds = bounds || !compact,
            foldLabels = compact && filter == null && !bounds,
        )
        check(roots.all { ExperimentalPhoneWindows.owns(it, scope.displayId) }) { "Target window moved. Read again." }
        elements = next
        previous = snapshot
        previousCompact = compact
        val body = "Secondary display #${scope.displayId}: ${root.packageName}\n" +
            snapshot.render(rows, old, args.optString("since_snapshot"))
        return timing.finish(body, rows.size, truncated, scope.displayId)
    }

    fun find(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        elements[id]?.takeIf {
            it.refresh() && it.isVisibleToUser && it.windowId == root.windowId
        }

    fun verifyElement(id: String, node: AccessibilityNodeInfo): String? {
        val snap = previous ?: return null
        if (!previousCompact || !snap.hasId(id)) return null
        val sensitive = node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType)
        val rawText = if (sensitive) "" else node.text?.toString()?.trim().orEmpty()
        val desc = if (sensitive) "" else node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (sensitive) "" else node.hintText?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
        val folded = if (snap.foldLabels && canLabelFromChild(node)) buttonLabel(node, node.getChild(0, 0)) else null
        val line = compactRow(node, Rect().also(node::getBoundsInScreen), folded ?: rawText, desc, hint, resId, snap.includeBounds)
        if (!snap.matches(id, line)) {
            return refusalMessage(
                PhoneRefusal.STALE_ELEMENT,
                "$id changed since the last snapshot. Read android_get_ui_tree(compact=true) for fresh ids.",
            )
        }
        return null
    }
}
