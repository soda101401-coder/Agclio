package com.agclio.data.automation

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction

/** Skip an unsupported direction on forward/back-only widgets. Recheck the target before fallback. */
internal inline fun AccessibilityNodeInfo.scrollNode(direction: String, stillCurrent: () -> Boolean): Boolean {
    val specific = when (direction) {
        "up" -> AccessibilityAction.ACTION_SCROLL_UP.id
        "down" -> AccessibilityAction.ACTION_SCROLL_DOWN.id
        "left" -> AccessibilityAction.ACTION_SCROLL_LEFT.id
        "right" -> AccessibilityAction.ACTION_SCROLL_RIGHT.id
        else -> return false
    }
    val generic = if (direction == "down" || direction == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
    val actions = actionList
    if (actions.none { it.id == specific } && actions.any { it.id == generic }) return performAction(generic)
    if (performAction(specific)) return true
    return stillCurrent() && performAction(generic)
}
