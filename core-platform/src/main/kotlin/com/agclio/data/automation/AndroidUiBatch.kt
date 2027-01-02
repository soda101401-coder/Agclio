
package com.agclio.data.automation

import com.agclio.data.automation.background.ExperimentalPhoneElements
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.automation.background.ExperimentalPhoneWindows
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import org.json.JSONArray
import org.json.JSONObject

/** A local transaction bound to one display and window. No generic tool dispatch, coordinates, intents or shell fallback. */
internal class AndroidUiBatch(
    private val service: AutomationAccessibilityService,
    private val epoch: Long,
    args: JSONObject,
    private val snapshot: UiSnapshot,
    private val admitted: (() -> Boolean)?,
    private val resolve: (String) -> AccessibilityNodeInfo?,
    private val display: ExperimentalPhoneElements? = null,
    private val readTree: (getRoot: () -> AccessibilityNodeInfo) -> String
) {
    private data class Step(
        val tool: String, val id: String, val text: String, val direction: String, val timeout: Long,
        val expected: String, val append: Boolean, val submit: Boolean
    )

    private fun checkAccess() {
        if (admitted?.invoke() == false || AutomationAccessibilityService.instance !== service ||
            AutomationControl.foregroundReadGeneration(service) != epoch) {
            throw GuiBatchStop(refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED, "Control changed or phone locked. Do not retry."))
        }
    }

    private fun activeRoot(prefetch: Int = 0): AccessibilityNodeInfo {
        checkAccess()
        val root = if (display == null) AndroidUiTreeRead.root(service, prefetch)
            else ExperimentalPhoneWindows.root(service, display.scope.displayId, prefetch = prefetch)
        return root ?: throw GuiBatchStop("No active window.")
    }

    private val changes = if (display == null) service.uiChanges else service.secondaryUiChanges
    private val origin = activeRoot()
    private val pkg = origin.packageName?.toString().orEmpty()
    private val window = origin.windowId
    private val readRequested: Boolean
    private val steps: List<Step>

    private fun sameScreen(root: AccessibilityNodeInfo) =
        root.windowId == window && root.packageName?.toString() == pkg && root == origin

    private fun checkedRoot(prefetch: Int = 0) = activeRoot(prefetch).also {
        if (!sameScreen(it)) throw GuiBatchStop(refusalMessage(PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN, "Window changed. Request a new snapshot."))
    }

    private fun target(id: String): AccessibilityNodeInfo {
        checkAccess()
        val n = resolve(id)
        if (n == null || n.windowId != window || n.packageName?.toString() != pkg ||
            !n.isVisibleToUser || !n.isEnabled || n.isPassword) throw GuiBatchStop("Target is unavailable.")
        val label = if (canLabelFromChild(n)) buttonLabel(n, n.getChild(0, 0)) else null
        val line = compactRow(n, Rect().also { n.getBoundsInScreen(it) }, label ?: n.text?.toString()?.trim().orEmpty(),
            n.contentDescription?.toString()?.trim().orEmpty(), n.hintText?.toString()?.trim().orEmpty(),
            n.viewIdResourceName?.substringAfter(":id/").orEmpty(), false)
        if (!snapshot.matches(id, line)) throw GuiBatchStop(refusalMessage(PhoneRefusal.STALE_ELEMENT, "Target changed. Request a new snapshot."))
        return n
    }

    private fun checkAction(step: Step, n: AccessibilityNodeInfo) {
        when (step.tool) {
            "android_tap" -> require(n.isClickable) { "Choose a clickable element." }
            "android_type_text" -> require(n.isEditable) { "Choose an editable element." }
            "android_scroll" -> require(n.isScrollable) { "Choose a scrollable element." }
        }
    }

    private fun JSONObject.only(vararg allowed: String) {
        require(keys().asSequence().all { it in allowed }) { "Unsupported batch argument." }
    }

    private fun clean(value: String): String {
        require(value.length <= 256 && value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
            "Use a short single-line value."
        }
        return value
    }

    init {
        args.only("snapshot", "steps", "include_final_snapshot")
        require(!args.has("include_final_snapshot") || args.get("include_final_snapshot") is Boolean)
        val base = UiSnapshot.scope(window, pkg, null, 120, false)
        require(pkg.isNotBlank() && pkg != service.packageName && window >= 0 &&
            snapshot.accepts(args.optString("snapshot"), display?.snapshotScope(base) ?: base)) {
            "Use the latest complete unfiltered compact snapshot with default options."
        }
        val items = args.getJSONArray("steps")
        require(items.length() in 1..20) { "Expected 1 to 20 steps." }
        val elementId = Regex(if (display == null) "e[0-9]+" else "bg${display.scope.generation}e[0-9]+")
        steps = List(items.length()) { i ->
            val raw = items.getJSONObject(i)
            raw.only("tool", "args", "guard")
            val tool = raw.getString("tool")
            val a = raw.getJSONObject("args")
            val guard = if (raw.has("guard")) raw.getJSONObject("guard") else JSONObject()
            guard.only("expect_text", "expect_package", "timeout_ms")
            require(!guard.has("expect_package") || guard.getString("expect_package") == pkg)
            if (guard.has("expect_text")) require(guard.get("expect_text") is String && guard.getString("expect_text").isNotBlank())
            if (a.has("text")) require(a.get("text") is String)
            if (a.has("key")) require(a.get("key") is String)
            val expected = clean(guard.optString("expect_text"))
            val id = a.optString("element_id")
            if (tool != "android_wait_for" && tool != "android_press_key") require(elementId.matches(id)) { "Use a current element ID." }
            val text = clean(if (tool == "android_press_key") a.optString("key") else a.optString("text"))
            val direction = a.optString("direction").lowercase()
            when (tool) {
                "android_tap" -> a.only("element_id")
                "android_type_text" -> {
                    a.only("element_id", "text", "append", "submit")
                    require(text.isNotEmpty())
                    require(!a.has("append") || a.get("append") is Boolean)
                    require(!a.has("submit") || a.get("submit") is Boolean)
                }
                "android_scroll" -> {
                    a.only("element_id", "direction")
                    require(direction in setOf("up", "down", "left", "right"))
                }
                "android_wait_for" -> { a.only("text", "timeout_ms"); require(text.isNotBlank() && expected.isEmpty()) }
                "android_press_key" -> {
                    a.only("key")
                    val keyName = text.trim()
                    val upper = keyName.uppercase().removePrefix("KEYCODE_")
                    require(Regex("^[A-Za-z0-9_+]+$").matches(keyName)) { "Invalid key in UI batch." }
                    require(upper !in setOf("HOME", "3", "APP_SWITCH", "187", "POWER", "26", "SLEEP", "223")) {
                        "Window-leaving system keys are not allowed in UI batch."
                    }
                    if (display != null) {
                        require(AutomationEditor.resolveKeyCode(keyName) != KeyEvent.KEYCODE_UNKNOWN) {
                            "Unknown key in UI batch."
                        }
                    }
                }
                else -> throw GuiBatchStop("Unsupported operation in UI batch.")
            }
            val timeout = if (tool == "android_wait_for") a.optLong("timeout_ms", 5000) else guard.optLong("timeout_ms", 1500)
            require(timeout in 100..5000)
            Step(tool, id, text, direction, timeout, expected, a.optBoolean("append"), a.optBoolean("submit"))
        }
        readRequested = args.optBoolean("include_final_snapshot", steps.last().tool != "android_wait_for")
        // Preflight every requested capability but refresh each distinct target only once.
        val targets = mutableMapOf<String, AccessibilityNodeInfo>()
        for (step in steps) {
            if (step.id.isNotEmpty()) checkAction(step, targets.getOrPut(step.id) { target(step.id) })
        }
    }

    private suspend fun perform(step: Step) {
        val query = if (step.tool == "android_wait_for") step.text else step.expected
        if (query.isNotEmpty()) {
            val found = withFullViews(service) {
                awaitGuiCondition(changes, step.timeout, ::checkAccess) {
                    checkedRoot().findAccessibilityNodeInfosByText(query).any { node ->
                        node.isVisibleToUser && !node.isPassword && node.windowId == window &&
                            display?.ownsSafeNode(node) != false && node.packageName?.toString() == pkg && (node.text?.toString() == query || node.contentDescription?.toString() == query)
                    }
                }
            }
            if (!found) throw GuiBatchStop("Condition timed out.")
        }
        if (step.tool == "android_wait_for") return
        if (step.tool == "android_press_key") {
            val root = checkedRoot()
            checkAccess()
            val normalizedKey = step.text.trim().replace(Regex("^KEYCODE_", RegexOption.IGNORE_CASE), "")
            var ok = display == null && AutomationEditor.sendKeyChord(service, normalizedKey, service.resolveSafeTarget(allowSelfPackage = false))
            if (!ok && (normalizedKey.equals("enter", ignoreCase = true) || normalizedKey.equals("return", ignoreCase = true) || normalizedKey == "66")) {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isEnabled && focused.isEditable &&
                    !focused.isPassword && !AutomationEditor.isSensitiveInputType(focused.inputType) &&
                    focused.windowId == window && (display == null ||
                        (focused.packageName?.toString() == pkg && display.ownsSafeNode(focused)))
                ) {
                    checkAccess()
                    ok = focused.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
                }
            }
            if (!ok && display != null) {
                val keyCode = AutomationEditor.resolveKeyCode(step.text)
                if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    checkAccess()
                    ok = ExperimentalPhoneSession.sendKey(display.scope, keyCode)
                }
            }
            if (!ok) throw GuiBatchStop("Android did not accept the key action. Do not replay.")
            return
        }
        val node = target(step.id)
        checkAction(step, node)
        checkedRoot()
        checkAccess()
        if (display != null && step.tool != "android_type_text" && !display.ownsSafeNode(node)) throw GuiBatchStop("Target moved or protected.")
        val ok = when (step.tool) {
            "android_tap" -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            "android_type_text" -> if (display != null) {
                display.setText(node, step.text, step.append, step.submit, ::checkAccess)
            } else AutomationEditor.commitText(
                svc = service,
                text = step.text,
                explicitNode = node,
                replaceExisting = !step.append,
                submit = step.submit,
            )
            "android_scroll" -> node.scrollNode(step.direction) {
                checkedRoot()
                display?.ownsSafeNode(node) ?: AndroidUiTreeRead.ownsElement(service, node)
            }
            else -> false
        }
        if (!ok) throw GuiBatchStop("Android did not accept the action. Do not replay.")
    }

    private fun clearElements() {
        if (display == null) AndroidAutomation.forgetElements() else display.clear()
    }

    suspend fun execute(): JSONObject {
        val result = try {
            runGuiBatch(steps.size, { checkedRoot() }, { perform(steps[it]) },
                if (readRequested) ({ readTree { checkedRoot(AndroidUiTreeRead.PREFETCH) } }) else null)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            clearElements()
            throw cancelled
        }
        if (result.readback == null) clearElements()
        val report = JSONObject()
            .put("status", if (result.stopped == null) "completed" else "halted")
            .put("completed_steps", result.completed)
            .put("total_steps", steps.size)
            .put("step_results", JSONArray().apply {
                repeat(result.completed) { i ->
                    put(JSONObject().put("step", i).put("tool", steps[i].tool).put("ok", true))
                }
            })
        if (result.stopped == null && steps.last().tool == "android_wait_for") report.put("expected_text_observed", true)
        if (result.stopped != null) {
            report.put("reason", result.stopped)
            if (result.completed < steps.size) report.put("next_unconfirmed_step", result.completed)
        }
        result.readback?.let { report.put("snapshot", it) }
        return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", report.toString())))
            .put("isError", result.stopped != null)
    }
}
