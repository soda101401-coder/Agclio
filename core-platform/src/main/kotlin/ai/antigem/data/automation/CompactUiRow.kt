package ai.antigem.data.automation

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
    val flags = collectFlags(node)
    if (flags.isNotEmpty()) append(' ').append(flags.joinToString(","))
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

private fun collectFlags(node: AccessibilityNodeInfo): Set<String> {
    val set = LinkedHashSet<String>()
    if (node.isClickable) set.add("click")
    if (node.isLongClickable) set.add("long")
    if (node.isEditable) set.add("edit")
    if (node.isScrollable) set.add("scroll")
    if (node.isCheckable) set.add(if (node.isChecked) "checked" else "unchecked")
    if (node.isSelected) set.add("sel")
    if (node.isFocused) set.add("focus")
    if (!node.isEnabled) set.add("disabled")
    if (node.isPassword) set.add("pwd")
    return set
}
