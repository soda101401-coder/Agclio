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
 * Uses [AccessibilityNodeInfo.ACTION_SET_TEXT] for a real editable node; Android 13+
 * [android.accessibilityservice.AccessibilityService.InputMethod] is retained for
 * keyboard-only editors and node paths that cannot express text. Both support
 * Unicode without switching the user's IME or touching the clipboard. Never
 * repeats a failed node write through the IME or writes into password fields.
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

        // Keyboard-only editor: retain a real scoped InputConnection, never shell text.
        if (explicitNode == null && target?.inputBinding != null) {
            if (requireSelection || !AndroidAutomation.mainGlobalActionTargetKnown(svc)) return false
            val binding = target.inputBinding
            val ime = svc.inputMethod ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (!ime.currentInputStarted || svc.editorBinding != binding ||
                !binding.matches(target.windowId, info.packageName, info.inputType)) return false
            val connection = ime.currentInputConnection ?: return false
            if (replaceExisting) {
                connection.performContextMenuAction(android.R.id.selectAll)
            }
            connection.commitText(text, 1, null)
            if (submit) submitViaConnection(connection, info)
            return true
        }

        // Prefer the explicit/current main-display editable node, as in the
        // original phone control path. Use the IME only when the node cannot
        // represent text entry, not to repeat an attempted node write.
        val rawNode = explicitNode ?: target?.focusedEditor
            ?: AndroidUiTreeRead.root(svc)?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        val node = resolveEditableNode(rawNode) ?: return false
        if (!node.refresh() || !node.isEnabled || !node.isEditable ||
            node.isPassword || isSensitiveInputType(node.inputType)
        ) return false
        if (target != null && node.windowId != target.windowId) return false
        if (explicitNode != null && !node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!node.refresh() || !node.isEnabled || !node.isEditable ||
                node.isPassword || isSensitiveInputType(node.inputType)) return false
        }
        val existing = normalizeEditableText(
            raw = node.text?.toString(),
            packageName = node.packageName?.toString(),
            viewId = node.viewIdResourceName,
            inputType = node.inputType,
            isShowingHint = node.isShowingHintText,
        )
        val selStart = minOf(node.textSelectionStart, node.textSelectionEnd)
        val selEnd = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (requireSelection) {
            if (afterDelete) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || selStart != 0 || selEnd != existing.length) {
                return false
            }
        }
        val replacement = editorReplacement(
            existing, text, replaceExisting, selStart, selEnd, node.text == null,
        )
        val nodeSupportsText = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

        fun currentConnection(): Pair<android.accessibilityservice.InputMethod.AccessibilityInputConnection, EditorInfo>? {
            if (!AndroidAutomation.mainGlobalActionTargetKnown(svc)) return null
            // A connection belongs to the real current editor, never merely a
            // package shared with the node. Check it only for this fallback.
            if (!node.refresh() || !node.isFocused || !node.isEnabled || !node.isEditable ||
                node.isPassword || isSensitiveInputType(node.inputType)) return null
            val liveTarget = svc.resolveSafeTarget(allowSelfPackage = true) ?: return null
            if (!sameEditorConnectionTarget(node.windowId, node.packageName?.toString(),
                    liveTarget.windowId, liveTarget.packageName, liveTarget.focusedEditor == node, target?.windowId)) return null
            val ime = svc.inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!ime.currentInputStarted || info.packageName != liveTarget.packageName ||
                isSensitiveInputType(info.inputType)) return null
            val connection = ime.currentInputConnection ?: return null
            return connection to info
        }

        return dispatchEditorText(
            replacement = replacement,
            supportsSetText = nodeSupportsText,
            setText = { value ->
                val accepted = node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                    },
                )
                if (!accepted) throw GuiBatchStop("Android did not confirm the text write. Inspect the editor. Do not replay.")
                if (!replaceExisting && selEnd < existing.length) {
                    val caret = selStart + text.length
                    if (!node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
                        },
                    )) throw GuiBatchStop("Text was set. Cursor position was not confirmed. Do not replay.")
                }
                if (submit) {
                    if (!node.refresh() || !node.isFocused || !node.isEnabled || !node.isEditable ||
                        node.isPassword || isSensitiveInputType(node.inputType)) {
                        throw GuiBatchStop("Text was set. Editor changed before submission. Do not replay.")
                    }
                    val enter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                    if (node.actionList.any { it.id == enter }) {
                        if (!node.performAction(enter)) throw GuiBatchStop("Text was set. Submission was not confirmed. Do not replay.")
                    } else {
                        val (connection, info) = currentConnection()
                            ?: throw GuiBatchStop("Text was set. No editor action was available to submit. Do not replay.")
                        submitViaConnection(connection, info)
                    }
                }
                accepted
            },
            commitText = {
                val (connection, info) = currentConnection() ?: return@dispatchEditorText false
                if (replaceExisting && existing.isNotEmpty() && !requireSelection) {
                    connection.performContextMenuAction(android.R.id.selectAll)
                }
                connection.commitText(text, 1, null)
                if (submit) submitViaConnection(connection, info)
                true
            },
        )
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
            if (requireSelection || !AndroidAutomation.mainGlobalActionTargetKnown(svc)) return false
            val ime = svc.inputMethod ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (isSensitiveInputType(info.inputType)) return false
            val connection = ime.currentInputConnection ?: return false
            val nav = navigationAction(chord, info.imeOptions) ?: return false
            connection.performEditorAction(nav)
            return true
        }

        // 2. Focused AccessibilityNodeInfo editor
        val rawNode = target?.focusedEditor
            ?: AndroidUiTreeRead.root(svc)?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        val node = resolveEditableNode(rawNode) ?: return false
        if (!node.refresh() || !node.isEnabled || !node.isFocused ||
            !node.isEditable || node.isPassword || isSensitiveInputType(node.inputType)
        ) return false
        if (target != null && node.windowId != target.windowId) return false

        val ime = svc.inputMethod.takeIf { AndroidAutomation.mainGlobalActionTargetKnown(svc) }
        val info = ime?.currentInputEditorInfo
        if (info != null && (info.packageName != node.packageName?.toString() || isSensitiveInputType(info.inputType))) {
            return false
        }
        val connection = ime?.takeIf { info != null && it.currentInputStarted }?.currentInputConnection

        val existing = normalizeEditableText(
            raw = node.text?.toString(),
            packageName = node.packageName?.toString(),
            viewId = node.viewIdResourceName,
            inputType = node.inputType,
            isShowingHint = node.isShowingHintText,
        )
        val selStart = minOf(node.textSelectionStart, node.textSelectionEnd)
        val selEnd = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (requireSelection) {
            if (afterDelete) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || selStart != 0 || selEnd != existing.length) {
                return false
            }
        }

        val normalized = normalizeEditorChord(chord)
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

private val SAMSUNG_CLOCK_UNIT_REGEX = Regex("^([\\p{Nd}]{1,2}), ([^\\p{Nd}\\r\\n,]{1,24})$")

/**
 * Strips known OEM accessibility text quirks (e.g. Samsung Clock `numberpicker_input`
 * appending ", minutes" outside the editable range, ported from Joyride `LegacyEditor.kt`).
 */
internal fun normalizeEditableText(
    raw: String?,
    packageName: String?,
    viewId: String?,
    inputType: Int,
    isShowingHint: Boolean,
): String {
    if (isShowingHint || raw == null) return ""
    val isNumber = (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER
    if (isNumber && packageName == "com.sec.android.app.clockpackage" &&
        viewId == "com.sec.android.app.clockpackage:id/numberpicker_input"
    ) {
        SAMSUNG_CLOCK_UNIT_REGEX.matchEntire(raw)?.let { return it.groupValues[1] }
    }
    return raw
}

/**
 * Normalizes macOS/Skydive editor chord aliases (`cmd+a`, `select_all`, `cmd+left`,
 * `option+right`, `cmd+y`, etc.) into Android editor chord syntax.
 */
internal fun normalizeEditorChord(raw: String): String {
    val trimmed = raw.trim()
    return when (trimmed.lowercase()) {
        "select_all", "cmd+a", "command+a", "meta+a", "super+a" -> "ctrl+a"
        "copy", "cmd+c", "command+c", "meta+c", "super+c" -> "ctrl+c"
        "cut", "cmd+x", "command+x", "meta+x", "super+x" -> "ctrl+x"
        "paste", "cmd+v", "command+v", "meta+v", "super+v" -> "ctrl+v"
        "undo", "cmd+z", "command+z", "meta+z", "super+z" -> "ctrl+z"
        "redo", "cmd+shift+z", "command+shift+z", "ctrl+y", "cmd+y", "command+y" -> "ctrl+shift+z"
        "cmd+left", "command+left" -> "Home"
        "cmd+right", "command+right" -> "End"
        "cmd+up", "command+up" -> "ctrl+Home"
        "cmd+down", "command+down" -> "ctrl+End"
        "option+left" -> "ctrl+Left"
        "option+right" -> "ctrl+Right"
        else -> trimmed
    }
}

/**
 * Resolves an editable target node, falling back to a bounded child scan when `FOCUS_INPUT`
 * lands on a non-editable host container (Joyride `SkydiveWindows.virtualEditor` parity).
 */
private fun resolveEditableNode(candidate: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    if (candidate.isEditable) return candidate
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(candidate)
    var remaining = 24
    var matched: AccessibilityNodeInfo? = null
    while (pending.isNotEmpty() && remaining > 0) {
        val node = pending.removeFirst()
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            val child = node.getChild(i) ?: continue
            if (child.isEditable && child.isEnabled && child.isVisibleToUser &&
                !child.isPassword && !AutomationEditor.isSensitiveInputType(child.inputType)
            ) {
                if (matched != null) return null // Ambiguous: multiple editable children.
                matched = child
            } else if (child.childCount > 0) {
                pending.addLast(child)
            }
        }
    }
    return matched
}

private fun splitsSurrogatePair(text: String, index: Int): Boolean =
    index > 0 && index < text.length &&
        Character.isHighSurrogate(text[index - 1]) &&
        Character.isLowSurrogate(text[index])

/** Compute the node operation without changing the user's text or selection. */
internal fun editorReplacement(
    existing: String, text: String, replaceExisting: Boolean,
    selStart: Int, selEnd: Int, noNodeText: Boolean,
): String? {
    if (replaceExisting) return text
    if (selStart < 0 || selEnd < selStart || selEnd > existing.length || (noNodeText && selEnd != 0)) return null
    if (splitsSurrogatePair(existing, selStart) || splitsSurrogatePair(existing, selEnd)) return null
    return existing.replaceRange(selStart, selEnd, text)
}

internal fun sameEditorConnectionTarget(
    nodeWindow: Int, nodePackage: String?, liveWindow: Int, livePackage: String,
    sameFocusedNode: Boolean, expectedWindow: Int?,
): Boolean = nodeWindow == liveWindow && nodePackage == livePackage && sameFocusedNode &&
    (expectedWindow == null || expectedWindow == liveWindow)

/** One text-write attempt; a failed node dispatch is not permission to repeat it via IME. */
internal inline fun dispatchEditorText(
    replacement: String?, supportsSetText: Boolean, setText: (String) -> Boolean, commitText: () -> Boolean,
): Boolean {
    return if (supportsSetText && replacement != null) setText(replacement) else commitText()
}
