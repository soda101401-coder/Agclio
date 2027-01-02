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
import com.agclio.data.automation.canShortCircuitTreeRead
import com.agclio.data.automation.canUseFilterTextFastPath
import kotlinx.coroutines.flow.StateFlow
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
    private var cachedWindowGen: Long = -1L
    private var cachedDisplayChanges: Long = -1L
    private var cachedEntries: List<Pair<AccessibilityNodeInfo, String>> = emptyList()
    private companion object {
        val sequence = java.util.concurrent.atomic.AtomicLong()
    }

    fun snapshotScope(base: String, compact: Boolean = true, allWindows: Boolean = false) =
        "${scope.displayId}:${scope.generation}:$compact:$allWindows:$base"

    fun clear() {
        elements.clear()
        previous = null
        previousCompact = false
        cachedWindowGen = -1L
        cachedDisplayChanges = -1L
        cachedEntries = emptyList()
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

    fun readback(
        root: AccessibilityNodeInfo, timing: AndroidUiTreeRead, since: String? = null,
        windowGeneration: Long = -1L, displayChanges: StateFlow<Long>? = null,
    ): String = read(
        listOf(root), JSONObject().put("compact", true).put("since_snapshot", since ?: previous?.token.orEmpty()),
        timing, windowGeneration, displayChanges,
    )

    fun read(
        roots: List<AccessibilityNodeInfo>,
        args: JSONObject,
        timing: AndroidUiTreeRead,
        windowGeneration: Long = -1L,
        displayChanges: StateFlow<Long>? = null,
    ): String {
        timing.rootsReady()
        require(roots.isNotEmpty()) { "No readable independent-display window." }
        val old = previous
        val prevWindowGen = cachedWindowGen
        val prevChanges = cachedDisplayChanges
        val prevEntries = cachedEntries
        val beforeChanges = displayChanges?.value ?: -1L
        val filter = args.optString("filter").ifBlank { null }
        val since = args.optString("since_snapshot")
        val profile = args.optString("tree_profile")
        val allWindows = args.optBoolean("all_windows")
        val compact = args.optBoolean("compact") || since.isNotBlank()
        val bounds = args.optBoolean("include_bounds")
        val max = args.optInt("max_elements", if (compact) 120 else 300).coerceIn(10, 2000)
        val rootScopes = roots.joinToString(":") { UiSnapshot.scope(it.windowId, it.packageName?.toString().orEmpty(), filter, max, bounds) }
        val expectedScope = snapshotScope(rootScopes, compact, allWindows)
        if (canShortCircuitTreeRead(
                since = since, treeProfile = profile, compact = compact, allWindows = allWindows,
                previous = old, expectedScope = expectedScope,
                cachedWindowGeneration = prevWindowGen, currentWindowGeneration = windowGeneration,
                cachedDisplayChanges = prevChanges, currentDisplayChanges = beforeChanges,
                cachedElementCount = prevEntries.size,
            ) && displayChanges?.value == beforeChanges
        ) {
            check(roots.all { ExperimentalPhoneWindows.owns(it, scope.displayId) }) { "Target window moved. Read again." }
            val next = linkedMapOf<String, AccessibilityNodeInfo>()
            val rows = linkedMapOf<String, String>()
            for ((node, row) in prevEntries) {
                val id = "bg${scope.generation}e${sequence.incrementAndGet()}"
                next[id] = node
                rows[id] = row
            }
            val snapshot = UiSnapshot.capture(
                expectedScope, rows, truncated = false,
                includeBounds = bounds || !compact,
                foldLabels = compact && filter == null && !bounds,
            )
            elements = next
            previous = snapshot
            previousCompact = compact
            cachedWindowGen = windowGeneration
            cachedDisplayChanges = beforeChanges
            cachedEntries = prevEntries
            timing.walkFinished()
            val body = "Secondary display #${scope.displayId}: ${roots.first().packageName}\n" +
                snapshot.render(rows, old, since)
            return timing.finish(body, rows.size, false, scope.displayId, cacheHit = true)
        }
        clear()
        if (canUseFilterTextFastPath(filter, profile, compact, allWindows) && roots.size == 1) {
            val root = roots.first()
            val matches = runCatching { root.findAccessibilityNodeInfosByText(filter!!) }.getOrNull().orEmpty()
            if (matches.isNotEmpty()) {
                val fastNext = linkedMapOf<String, AccessibilityNodeInfo>()
                val fastRows = linkedMapOf<String, String>()
                val fastRect = Rect()
                var fastTruncated = false
                for (node in matches) {
                    if (!node.isVisibleToUser || node.windowId != root.windowId) continue
                    val sensitive = node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType)
                    val label = if (sensitive) "" else node.text?.toString()?.trim().orEmpty()
                    val desc = if (sensitive) "" else node.contentDescription?.toString()?.trim().orEmpty()
                    val relevant = isUiRow(node, label, desc)
                    val hint = if (relevant && !sensitive) node.hintText?.toString()?.trim().orEmpty() else ""
                    val resId = if (relevant) node.viewIdResourceName?.substringAfter(":id/").orEmpty() else ""
                    if (!relevant || !matchesUiFilter(filter, label, desc, hint, resId)) continue
                    if (fastRows.size >= max) { fastTruncated = true; break }
                    val id = "bg${scope.generation}e${sequence.incrementAndGet()}"
                    fastNext[id] = node
                    node.getBoundsInScreen(fastRect)
                    fastRows[id] = compactRow(node, fastRect, label, desc, hint, resId, bounds)
                }
                if (fastRows.isNotEmpty()) {
                    timing.walkFinished()
                    check(ExperimentalPhoneWindows.owns(root, scope.displayId)) { "Target window moved. Read again." }
                    val snapshot = UiSnapshot.capture(expectedScope, fastRows, fastTruncated, includeBounds = bounds, foldLabels = false)
                    elements = fastNext
                    previous = snapshot
                    previousCompact = true
                    if (!fastTruncated && windowGeneration >= 0L && beforeChanges >= 0L && displayChanges?.value == beforeChanges) {
                        cachedWindowGen = windowGeneration
                        cachedDisplayChanges = beforeChanges
                        cachedEntries = fastRows.entries.mapNotNull { (id, row) -> fastNext[id]?.let { it to row } }
                    }
                    val body = "Secondary display #${scope.displayId}: ${root.packageName}\n" +
                        snapshot.render(fastRows, old, since)
                    return timing.finish(body, fastRows.size, fastTruncated, scope.displayId, filterFastPath = true)
                }
            }
        }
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
        val snapshot = UiSnapshot.capture(
            expectedScope,
            rows, truncated,
            includeBounds = bounds || !compact,
            foldLabels = compact && filter == null && !bounds,
        )
        check(roots.all { ExperimentalPhoneWindows.owns(it, scope.displayId) }) { "Target window moved. Read again." }
        elements = next
        previous = snapshot
        previousCompact = compact
        if (compact && !truncated && !allWindows && windowGeneration >= 0L && beforeChanges >= 0L && displayChanges?.value == beforeChanges) {
            cachedWindowGen = windowGeneration
            cachedDisplayChanges = beforeChanges
            cachedEntries = rows.entries.mapNotNull { (id, row) -> next[id]?.let { it to row } }
        }
        val body = "Secondary display #${scope.displayId}: ${root.packageName}\n" +
            snapshot.render(rows, old, since)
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
