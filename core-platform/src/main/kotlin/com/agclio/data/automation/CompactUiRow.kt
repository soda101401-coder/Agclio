package com.agclio.data.automation

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Only format nodes already accepted by the existing accessibility walk. */
internal fun compactRow(
    node: AccessibilityNodeInfo, rect: Rect, label: String, desc: String, hint: String,
    resourceId: String, includeBounds: Boolean
): String = buildString {
    fun clean(value: String, limit: Int) = value.take(limit).replace('\n', ' ').replace('\r', ' ')
    append(inferRole(node, node.className?.toString()?.substringAfterLast('.').orEmpty()))
    if (!node.isPassword) {
        if (label.isNotEmpty()) append(" \"").append(clean(label, 100)).append('"')
        if (desc.isNotEmpty() && desc != label) append(" desc=\"").append(clean(desc, 80)).append('"')
        if (hint.isNotEmpty() && hint != label && hint != desc) append(" hint=\"").append(clean(hint, 60)).append('"')
    }
    if (resourceId.isNotEmpty()) append(" id=").append(clean(resourceId, 120))
    append(" @").append(rect.centerX()).append(',').append(rect.centerY())
    if (includeBounds) append(" [").append(rect.flattenToString()).append(']')
    appendFlags(node)
}

private fun inferRole(node: AccessibilityNodeInfo, classShort: String): String {
    val cls = classShort.lowercase()
    return when {
        node.isEditable || cls.contains("edittext") || cls.contains("autocomplete") -> "input"
        node.isCheckable && (cls.contains("switch") || cls.contains("toggle")) -> "switch"
        node.isCheckable && cls.contains("radio") -> "radio"
        node.isCheckable -> "check"
        cls.contains("button") -> "btn"
        cls.contains("imageview") || cls == "image" -> "img"
        cls.contains("recyclerview") || cls.contains("listview") || cls.contains("gridview") ||
            cls.contains("scrollview") || cls.contains("viewpager") || (node.isScrollable && !node.isClickable) -> "list"
        cls.contains("webview") -> "web"
        cls.contains("tab") -> "tab"
        cls.contains("seekbar") || cls.contains("slider") || cls.contains("progressbar") -> "slider"
        cls.contains("textview") || cls == "text" -> "text"
        node.isClickable || node.isLongClickable -> "btn"
        else -> "view"
    }
}

// Fixed order is part of the snapshot fingerprint. Each flag occurs at most once.
private fun StringBuilder.appendFlags(node: AccessibilityNodeInfo) {
    val start = length
    fun flag(name: String) {
        append(if (length == start) ' ' else ',').append(name)
    }
    if (node.isClickable) flag("click")
    if (node.isLongClickable) flag("long")
    if (node.isEditable) flag("edit")
    if (node.isScrollable) flag("scroll")
    if (node.isCheckable) flag(if (node.isChecked) "checked" else "unchecked")
    if (node.isSelected) flag("sel")
    if (node.isFocused) flag("focus")
    if (!node.isEnabled) flag("disabled")
    if (node.isPassword) flag("pwd")
}

internal fun isUiRow(node: AccessibilityNodeInfo, label: String, desc: String): Boolean =
    label.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isLongClickable ||
        node.isEditable || node.isScrollable || node.isCheckable

internal fun matchesUiFilter(filter: String?, label: String, desc: String, hint: String, id: String): Boolean =
    filter == null || label.contains(filter, true) || desc.contains(filter, true) ||
        hint.contains(filter, true) || id.contains(filter, true)

/** Fold only an unambiguous, passive leaf into its clickable parent in compact snapshots. */
internal fun canLabelFromChild(node: AccessibilityNodeInfo): Boolean =
    node.childCount == 1 && node.isClickable && !node.isEditable && !node.isScrollable &&
        !node.isPassword && !AutomationEditor.isSensitiveInputType(node.inputType) &&
        node.text.isNullOrBlank() && node.contentDescription.isNullOrBlank() && node.hintText.isNullOrBlank()

internal fun buttonLabel(parent: AccessibilityNodeInfo, child: AccessibilityNodeInfo?): String? {
    if (child == null || child.windowId != parent.windowId || child.packageName != parent.packageName ||
        !child.isVisibleToUser || child.childCount != 0 || child.isClickable || child.isLongClickable ||
        child.isCheckable || child.isEditable || child.isScrollable || child.isSelected || child.isFocused || child.isFocusable ||
        child.isEnabled != parent.isEnabled || child.isPassword || AutomationEditor.isSensitiveInputType(child.inputType) ||
        !child.viewIdResourceName.isNullOrEmpty() || !child.hintText.isNullOrBlank()) return null
    return soleLabel(child.text?.toString(), child.contentDescription?.toString())
}

internal fun soleLabel(text: String?, description: String?): String? {
    val label = text?.trim().orEmpty()
    val desc = description?.trim().orEmpty()
    return when {
        label.isEmpty() -> desc.takeIf { it.isNotEmpty() }
        desc.isEmpty() || label == desc -> label
        else -> null
    }
}
