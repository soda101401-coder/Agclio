package com.agclio.data.automation

import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo

/**
 * Unified native text & key editor for Android Automation (MCP + real-time drivers).
 *
 * Uses Android 13+ [android.accessibilityservice.AccessibilityService.InputMethod]
 * (`currentInputConnection`) as the primary path so text entry works across Flutter,
 * WebView, Compose, and custom editors with full Unicode/Chinese support, without
 * switching the user's IME or touching the clipboard. Falls back to
 * [AccessibilityNodeInfo.ACTION_SET_TEXT] partial-range replacement when no IME
 * connection is active. Never writes into password fields.
 */
object AutomationEditor {

    fun isSensitiveInputType(inputType: Int): Boolean =
        when (inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) {
            0x81, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD
            0x91, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            0xe1, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_WEB_PASSWORD
            0x12, // TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD
            -> true
            else -> false
        }

    /**
     * Form-navigation actions allowed for Tab / Enter on keyboard-only editors.
     * Tab may advance to the next field, never activate Send, Go, or Done.
     */
    fun navigationAction(key: String, imeOptions: Int): Int? {
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        return when (key.lowercase()) {
            "tab" -> EditorInfo.IME_ACTION_NEXT.takeIf {
                action == it || (imeOptions and EditorInfo.IME_FLAG_NAVIGATE_NEXT) != 0
            }
            "enter", "return" -> action.takeIf {
                (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0 &&
                    (it == EditorInfo.IME_ACTION_NEXT || it == EditorInfo.IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    /**
     * Commits plain text to the currently focused editor (or explicit [explicitNode]).
     *
     * @param replaceExisting When true (typical MCP `android_type_text` without `append`),
     *   selects and replaces the current field text; when false, inserts at cursor.
     * @param requireSelection When true, verifies the full text is selected (or empty when
     *   [afterDelete] is true) before committing so destructive sequences never corrupt text.
     */
    fun commitText(
        svc: AutomationAccessibilityService,
        text: String,
        target: AutomationAccessibilityService.WindowTarget? = null,
        explicitNode: AccessibilityNodeInfo? = null,
        replaceExisting: Boolean = false,
        requireSelection: Boolean = false,
        afterDelete: Boolean = false,
        submit: Boolean = false,
    ): Boolean {
        if (text.isEmpty() || text.length > 8192) return false

        // 1. Keyboard-only editor (root == null, e.g. custom canvas / WebView / game)
        if (explicitNode == null && target?.inputBinding != null) {
            if (requireSelection) return false
            val ime = svc.inputMethod ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (isSensitiveInputType(info.inputType)) return false
            val connection = ime.currentInputConnection ?: return false
            if (replaceExisting) {
                connection.performContextMenuAction(android.R.id.selectAll)
            }
            connection.commitText(text, 1, null)
            if (submit) submitViaConnection(connection, info)
            return true
        }

        // 2. Standard AccessibilityNodeInfo-backed editor
        val node = explicitNode
            ?: svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        if (!node.refresh() || !node.isEnabled || !node.isEditable ||
            node.isPassword || isSensitiveInputType(node.inputType)
        ) return false
        if (target != null && node.windowId != target.windowId) return false
        if (explicitNode != null && !node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.refresh()
        }

        val ime = svc.inputMethod
        val info = ime?.currentInputEditorInfo
        val samePackage = info != null &&
            (node.packageName == null || info.packageName == node.packageName?.toString())
        if (info != null && isSensitiveInputType(info.inputType)) return false
        val connection = if (samePackage && ime.currentInputStarted && node.isFocused) {
            ime.currentInputConnection
        } else null

        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val selStart = minOf(node.textSelectionStart, node.textSelectionEnd)
        val selEnd = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (requireSelection) {
            if (afterDelete) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || selStart != 0 || selEnd != existing.length) {
                return false
            }
        }

        if (connection != null && info != null) {
            if (replaceExisting && existing.isNotEmpty() && !requireSelection) {
                connection.performContextMenuAction(android.R.id.selectAll)
            }
            connection.commitText(text, 1, null)
            if (submit) submitViaConnection(connection, info)
            return true
        }

        // 3. Fallback when no InputConnection is attached: safe ACTION_SET_TEXT
        val replacement = if (replaceExisting) {
            text
        } else {
            if (selStart < 0 || selEnd > existing.length || (node.text == null && selEnd != 0)) {
                return false
            }
            existing.replaceRange(selStart, selEnd, text)
        }
        val ok = node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replacement)
            },
        )
        if (ok && !replaceExisting && selEnd < existing.length) {
            val caret = selStart + text.length
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
                },
            )
        }
        if (ok && submit) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    /**
     * Dispatches an editor key or keyboard chord (e.g. `ctrl+a`, `BackSpace`, `Delete`,
     * `ctrl+shift+z`, `Left`, `ctrl+Right`, `Tab`, `Enter`, single alphanumeric char).
     */
    fun sendKeyChord(
        svc: AutomationAccessibilityService,
        chord: String,
        target: AutomationAccessibilityService.WindowTarget? = null,
        requireSelection: Boolean = false,
        afterDelete: Boolean = false,
    ): Boolean {
        if (chord.isBlank()) return false

        // 1. Keyboard-only editor (root == null)
        if (target?.inputBinding != null) {
            if (requireSelection) return false
            val ime = svc.inputMethod ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (isSensitiveInputType(info.inputType)) return false
            val connection = ime.currentInputConnection ?: return false
            val nav = navigationAction(chord, info.imeOptions) ?: return false
            connection.performEditorAction(nav)
            return true
        }

        // 2. Focused AccessibilityNodeInfo editor
        val node = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        if (!node.refresh() || !node.isEnabled || !node.isFocused ||
            !node.isEditable || node.isPassword || isSensitiveInputType(node.inputType)
        ) return false
        if (target != null && node.windowId != target.windowId) return false

        val ime = svc.inputMethod
        val info = ime?.currentInputEditorInfo
        if (info != null && (info.packageName != node.packageName?.toString() || isSensitiveInputType(info.inputType))) {
            return false
        }
        val connection = if (info != null && ime.currentInputStarted) ime.currentInputConnection else null

        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val selStart = minOf(node.textSelectionStart, node.textSelectionEnd)
        val selEnd = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (requireSelection) {
            if (afterDelete) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || selStart != 0 || selEnd != existing.length) {
                return false
            }
        }

        val normalized = chord.trim()
        if (normalized.equals("ctrl+a", ignoreCase = true)) {
            if (existing.isEmpty()) return false
            if (connection != null) {
                connection.performContextMenuAction(android.R.id.selectAll)
                return true
            }
            return node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
                },
            )
        }

        if (connection == null || info == null) return false

        if (normalized.equals("tab", ignoreCase = true)) {
            val action = navigationAction(normalized, info.imeOptions) ?: return false
            connection.performEditorAction(action)
            return true
        }
        if (normalized.equals("ctrl+c", ignoreCase = true)) {
            connection.performContextMenuAction(android.R.id.copy)
            return true
        }
        if (normalized.equals("ctrl+x", ignoreCase = true)) {
            connection.performContextMenuAction(android.R.id.cut)
            return true
        }
        if (normalized.equals("ctrl+v", ignoreCase = true)) {
            connection.performContextMenuAction(android.R.id.paste)
            return true
        }
        if (normalized.equals("ctrl+z", ignoreCase = true)) {
            connection.performContextMenuAction(android.R.id.undo)
            return true
        }
        if (normalized.equals("ctrl+shift+z", ignoreCase = true)) {
            connection.performContextMenuAction(android.R.id.redo)
            return true
        }

        val key = normalized.substringAfterLast('+').lowercase()
        val code = when (key) {
            "backspace", "del" -> KeyEvent.KEYCODE_DEL
            "delete", "forward_del", "forward_delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            "left", "dpad_left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right", "dpad_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "up", "dpad_up" -> KeyEvent.KEYCODE_DPAD_UP
            "down", "dpad_down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "home", "move_home" -> KeyEvent.KEYCODE_MOVE_HOME
            "end", "move_end" -> KeyEvent.KEYCODE_MOVE_END
            "enter", "return" -> {
                val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
                if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                    connection.performEditorAction(action)
                    return true
                }
                KeyEvent.KEYCODE_ENTER
            }
            else -> {
                if (!normalized.matches(Regex("[a-zA-Z0-9]"))) return false
                connection.commitText(normalized, 1, null)
                return true
            }
        }
        val lower = normalized.lowercase()
        val meta = (if ("ctrl+" in lower) KeyEvent.META_CTRL_ON else 0) or
            (if ("shift+" in lower) KeyEvent.META_SHIFT_ON else 0)
        val now = SystemClock.uptimeMillis()
        connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta))
        connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta))
        return true
    }

    /** Resolves a key name (e.g. BACK, ENTER, KEYCODE_DEL) or numeric code to an Android KeyEvent keyCode. */
    fun resolveKeyCode(raw: String): Int {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return KeyEvent.KEYCODE_UNKNOWN
        trimmed.toIntOrNull()?.let { return if (it > KeyEvent.KEYCODE_UNKNOWN) it else KeyEvent.KEYCODE_UNKNOWN }
        val normalized = trimmed.uppercase().removePrefix("KEYCODE_")
        return when (normalized) {
            "BACK" -> KeyEvent.KEYCODE_BACK
            "ENTER", "RETURN" -> KeyEvent.KEYCODE_ENTER
            "DEL", "BACKSPACE" -> KeyEvent.KEYCODE_DEL
            "FORWARD_DEL", "DELETE", "FORWARD_DELETE" -> KeyEvent.KEYCODE_FORWARD_DEL
            "TAB" -> KeyEvent.KEYCODE_TAB
            "SPACE" -> KeyEvent.KEYCODE_SPACE
            "ESC", "ESCAPE" -> KeyEvent.KEYCODE_ESCAPE
            "LEFT", "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "RIGHT", "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "UP", "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
            "DOWN", "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "MOVE_HOME" -> KeyEvent.KEYCODE_MOVE_HOME
            "END", "MOVE_END" -> KeyEvent.KEYCODE_MOVE_END
            else -> KeyEvent.keyCodeFromString("KEYCODE_$normalized")
        }
    }

    private fun submitViaConnection(
        connection: android.accessibilityservice.InputMethod.AccessibilityInputConnection,
        info: EditorInfo,
    ) {
        val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
        if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
            connection.performEditorAction(action)
        } else {
            val now = SystemClock.uptimeMillis()
            connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, 0))
            connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, 0))
        }
    }
}
