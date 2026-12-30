package com.agclio.data.automation.background

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.graphics.Path
import android.graphics.Rect
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AndroidUiTreeRead
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.PhoneAppMemory
import com.agclio.data.automation.awaitGuiCondition
import com.agclio.data.automation.awaitUiIdle
import com.agclio.data.automation.resolveDisplayPage
import com.agclio.data.automation.scrollNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Only the authenticated existing phone socket supplies an owner. Experimental actions never
 * translate to main-screen operations or open a second MCP transport.
 */
internal object ExperimentalPhoneAutomation {
    /** Bind an ordinary call to its actual screen selection before dispatch. */
    fun foregroundScope(admitted: (() -> Boolean)?): (() -> Boolean)? {
        val generation = ExperimentalPhoneSession.modeGeneration
        if (ExperimentalPhoneSession.enabled) return null
        return { !ExperimentalPhoneSession.enabled && ExperimentalPhoneSession.modeGeneration == generation &&
            admitted?.invoke() != false }
    }

    private var cache: ExperimentalPhoneElements? = null

    fun unavailable(): JSONObject {
        val reason = (ExperimentalPhoneSession.state.value as? ExperimentalPhoneSession.State.Failed)?.message
        return error((reason ?: "Secondary display is not ready.") +
            " Turn off Background phone control in Settings to return to the main screen. No action was dispatched.")
    }

    suspend fun call(
        context: Context, name: String, args: JSONObject,
        owner: ExperimentalPhoneOwner, initial: ExperimentalPhoneSession.Scope,
        admitted: () -> Boolean, binary: ((ByteArray) -> Unit)?,
    ): JSONObject {
        val service = AutomationAccessibilityService.instance ?: return error("Accessibility service disconnected.")
        val mode = ExperimentalPhoneSession.modeGeneration
        var scope = initial
        fun selected() = admitted() && ExperimentalPhoneSession.enabled && ExperimentalPhoneSession.modeGeneration == mode
        fun validDisplay() = scope.independent && scope.displayId != Display.DEFAULT_DISPLAY &&
            ExperimentalPhoneSession.isStillCurrent(scope)
        return try {
            // Reuse phone admission/serialization. Verify full OS authorization once on entry,
            // then rely on in-memory session state (lifecycle listeners revoke active on lock/loss).
            AutomationControl.execute(service, name, ::selected) { control, epoch ->
                fun checkActive() {
                    control()
                    check(validDisplay()) { "Independent display scope changed or phone locked; do not replay." }
                }
                control()
                check(scope.independent && scope.displayId != Display.DEFAULT_DISPLAY &&
                    ExperimentalPhoneSession.isCurrent(scope) &&
                    AutomationControl.automaticUiReadGeneration(service) == epoch) {
                    "Independent display scope changed or phone locked; do not replay."
                }
                if (name == "android_get_status") return@execute text(JSONObject()
                    .put("mode", "secondary_display").put("display_id", scope.displayId)
                    .put("width", scope.width).put("height", scope.height)
                    .put("foreground_package", if (scope.targetPackage.isBlank()) JSONObject.NULL else
                        ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0)?.packageName?.toString()
                            ?: JSONObject.NULL).toString())
                if (name == "android_get_device_info") return@execute text(com.agclio.data.automation.AndroidAutomation.deviceInfo(context, args.optString("sections"))
                    .put("operation_display", JSONObject().put("id", scope.displayId).put("width", scope.width).put("height", scope.height)).toString(2))
                if (name == "android_list_apps") return@execute text(listApps(context, args.optString("filter")))
                if (name == "android_app_note") {
                    return@execute PhoneAppMemory.handleTool(context, args, scope.targetPackage.ifBlank { null })
                }
                fun currentElements(): ExperimentalPhoneElements =
                    cache?.takeIf { it.owner == owner && it.scope == scope && it.epoch == epoch }
                        ?: ExperimentalPhoneElements(owner, scope, epoch).also { cache = it }
                suspend fun finish(result: JSONObject, settleFrom: Long? = null): JSONObject {
                    checkActive()
                    val expected = args.optString("expected_text")
                    if (expected.isNotBlank()) {
                        val verified = waitFor(service, scope, JSONObject().put("text", expected), ::checkActive)
                        if (verified.optBoolean("isError")) return error("Action dispatched. Inspect the display to verify the result.")
                        result.getJSONArray("content").put(JSONObject().put("type", "text").put("text", "Expected text observed."))
                    } else if (settleFrom != null && args.optBoolean("include_final_snapshot", true)) {
                        // Brief event-driven settle so readback captures page transitions instead of stale pre-action UI.
                        awaitUiIdle(service.secondaryDisplayChanges, quietMs = 80L, initialWaitMs = 120L, maxMs = 450L, baseline = settleFrom)
                        checkActive()
                    }
                    if (args.optBoolean("include_final_snapshot", true)) appendReadback(service, currentElements(), result)
                    checkActive()
                    return result
                }
                if (name == "android_launch_app" || name == "android_open_intent") {
                    val page = if (name == "android_open_intent") resolveDisplayPage(context.packageManager, args) else null
                    val component = if (page != null) requireNotNull(page.component) else
                        resolveLaunch(context, args) ?: return@execute error("No launchable app matches the request.")
                    if (page == null && scope.targetPackage == component.packageName &&
                        ExperimentalPhoneWindows.hasTarget(service, scope.displayId, component.packageName)) {
                        val activeMsg = PhoneAppMemory.withNotes(context, component.packageName, owner.toString(),
                            "${component.packageName} is active on independent display #${scope.displayId}.", force = true)
                        return@execute finish(text(activeMsg))
                    }
                    checkActive()
                    cache = null
                    val launched = ExperimentalPhoneSession.launch(scope, component, page).getOrThrow()
                    check(launched.displayId == scope.displayId && launched.generation == scope.generation &&
                        launched.independent) { "Independent display changed during launch; do not replay." }
                    scope = launched
                    val active = "${component.packageName} is active on independent display #${scope.displayId}."
                    val baseMsg = if (page != null && args.optString("expected_text").isBlank()) {
                        "$active Page request dispatched. Verify the destination from the current view."
                    } else active
                    val message = PhoneAppMemory.withNotes(context, component.packageName, owner.toString(), baseMsg, force = true)
                    return@execute finish(text(message))
                }
                if (scope.targetPackage.isBlank()) return@execute error("Secondary display is empty. Call android_launch_app or android_open_intent first.")
                val elements = currentElements()
                if (name == "android_batch") {
                    return@execute elements.batch(service, args) { selected() && validDisplay() }.execute()
                }
                if (name == "android_get_ui_tree") {
                    val timing = AndroidUiTreeRead()
                    val roots = ExperimentalPhoneWindows.roots(service, scope.displayId, args.optBoolean("all_windows"))
                    val pkg = roots.firstOrNull()?.packageName?.toString()
                    val tree = elements.read(roots, args, timing)
                    checkActive()
                    return@execute text(PhoneAppMemory.withNotes(context, pkg, owner.toString(), tree))
                }
                if (name == "android_wait_for") {
                    return@execute waitFor(service, scope, args, ::checkActive).also { checkActive() }
                }
                fun activeRoot(): AccessibilityNodeInfo? =
                    ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0)
                val beforeEvents = service.secondaryDisplayChanges.value
                val result = when (name) {
                    "android_screenshot" -> {
                        val focused = activeRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (focused != null && sensitive(focused)) return@execute error("Protected editor; manual takeover required.")
                        ExperimentalPhoneCapture.screenshot(service, scope, args, binary, ::checkActive)
                    }
                    "android_tap" -> tap(service, scope, ::activeRoot, elements, args, ::checkActive)
                    "android_swipe" -> {
                        swipe(service, scope, args.getDouble("x1").toFloat(), args.getDouble("y1").toFloat(),
                            args.getDouble("x2").toFloat(), args.getDouble("y2").toFloat(),
                            args.optLong("duration_ms", 300), ::checkActive)
                    }
                    "android_scroll" -> scroll(service, scope, ::activeRoot, elements, args, ::checkActive)
                    "android_type_text" -> {
                        val root = activeRoot()
                            ?: return@execute error("No active window on the secondary display. Call android_launch_app or android_open_intent.")
                        type(root, elements, args, ::checkActive)
                    }
                    "android_global_action" -> {
                        when (args.optString("action").lowercase()) {
                            "back" -> {
                                checkActive()
                                if (ExperimentalPhoneSession.sendKey(scope, KeyEvent.KEYCODE_BACK)) text("Sent back to independent display.")
                                else error("Independent display refused back.")
                            }
                            else -> error("This Android global action is only available on the main display.")
                        }
                    }
                    "android_press_key" -> {
                        val rawKey = args.optString("key").trim()
                        val keyCode = AutomationEditor.resolveKeyCode(rawKey)
                        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
                            error("Unknown key \"$rawKey\".")
                        } else {
                            val focused = if (keyCode == KeyEvent.KEYCODE_ENTER) activeRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) else null
                            val handledByEditor = keyCode == KeyEvent.KEYCODE_ENTER &&
                                focused != null && !sensitive(focused) && focused.isEditable &&
                                ExperimentalPhoneWindows.owns(focused, scope.displayId) &&
                                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                            if (handledByEditor) {
                                text("Editor action sent.")
                            } else {
                                checkActive()
                                if (ExperimentalPhoneSession.sendKey(scope, keyCode)) text("Pressed $rawKey on independent display.")
                                else error("Independent display refused key $rawKey.")
                            }
                        }
                    }
                    else -> error("This tool runs in main-display mode only. Use UI actions, launch/intent, press_key, or global_action(back) on the secondary display.")
                }
                if (!result.optBoolean("isError") && name in ACTIONS) finish(result, settleFrom = beforeEvents)
                else result.also { checkActive() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private fun appendReadback(
        service: AutomationAccessibilityService, elements: ExperimentalPhoneElements,
        result: JSONObject,
    ) {
        val timing = AndroidUiTreeRead()
        val value = try {
            ExperimentalPhoneWindows.root(service, elements.scope.displayId)?.let { elements.readback(it, timing) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            null
        } ?: run {
            elements.clear()
            "Action dispatched. Read the independent display to verify the result."
        }
        result.getJSONArray("content").put(JSONObject().put("type", "text").put("text", value))
    }

    private suspend fun tap(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, activeRoot: () -> AccessibilityNodeInfo?,
        elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val long = args.optBoolean("long_press")
        val id = args.optString("element_id")
        val node = if (id.isNotBlank()) {
            val root = activeRoot() ?: return error("No active window on the secondary display. Call android_launch_app or android_open_intent.")
            elements.find(root, id) ?: return error("Stale independent-display element. Read the target again.")
        } else null
        val target = node?.let { generateSequence(it) { n -> n.parent }.firstOrNull { n -> if (long) n.isLongClickable else n.isClickable } }
        if (target != null) {
            checkActive()
            check(ExperimentalPhoneWindows.owns(target, scope.displayId)) { "The target moved out of the independent display." }
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            return if (target.performAction(action)) text("Target node tapped.") else error("The target node refused the action.")
        }
        val bounds = node?.let { Rect().also(it::getBoundsInScreen) }
        val x = bounds?.exactCenterX() ?: args.getDouble("x").toFloat()
        val y = bounds?.exactCenterY() ?: args.getDouble("y").toFloat()
        if (!inside(scope, x, y)) return error("Point is outside the independent display.")
        return if (gesture(service, scope, Path().apply { moveTo(x,y) }, if (long) 600L else 45L, checkActive))
            text("Tapped independent display.") else error("Android cancelled the independent-display tap.")
    }

    private suspend fun swipe(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        x1: Float, y1: Float, x2: Float, y2: Float, duration: Long, checkActive: () -> Unit,
    ): JSONObject {
        if (!inside(scope, x1, y1) || !inside(scope, x2, y2)) return error("Swipe is outside the independent display.")
        return if (gesture(service, scope, Path().apply { moveTo(x1,y1); lineTo(x2,y2) }, duration, checkActive))
            text("Swiped independent display.") else error("Android cancelled the independent-display swipe.")
    }

    private suspend fun scroll(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, activeRoot: () -> AccessibilityNodeInfo?,
        elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val direction = args.getString("direction").lowercase()
        val id = args.optString("element_id")
        if (id.isNotBlank()) {
            val root = activeRoot() ?: return error("No active window on the secondary display. Call android_launch_app or android_open_intent.")
            val node = elements.find(root, id) ?: return error("Stale independent-display element.")
            val scrollable = generateSequence(node) { it.parent }.firstOrNull { it.isScrollable }
                ?: return error("The target element is not scrollable.")
            checkActive()
            check(ExperimentalPhoneWindows.owns(scrollable, scope.displayId)) { "The scroll target moved out of the independent display." }
            val ok = scrollable.scrollNode(direction) {
                checkActive()
                ExperimentalPhoneWindows.owns(scrollable, scope.displayId)
            }
            return if (ok) text("Target scrolled.") else error("The target refused scrolling.")
        }
        val d = args.optDouble("distance", 0.5).coerceIn(0.1, 0.9).toFloat()
        val cx = scope.width / 2f
        val cy = scope.height / 2f
        val (dx, dy) = when (direction) {
            "down" -> 0f to -cy * d
            "up" -> 0f to cy * d
            "right" -> -cx * d to 0f
            "left" -> cx * d to 0f
            else -> return error("Unknown scroll direction.")
        }
        return swipe(service, scope, cx - dx, cy - dy, cx + dx, cy + dy, 350, checkActive)
    }

    private fun type(
        root: AccessibilityNodeInfo, elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val id = args.optString("element_id")
        val node = (if (id.isNotBlank()) elements.find(root, id) else root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
            ?: return error("No current editable target node.")
        // elements.find already refreshed the explicit node and validated its window.
        if ((id.isBlank() && !node.refresh()) || !node.isEditable || !node.isEnabled || sensitive(node))
            return error("The target editor is unavailable or protected.")
        val input = args.getString("text")
        if (input.isEmpty()) return error("No text to type.")
        checkActive()
        if (!elements.setText(node, input, args.optBoolean("append"), args.optBoolean("submit"), checkActive)) {
            return error("The target editor refused SET_TEXT.")
        }
        return text("Target text set without using the device's global keyboard.")
    }

    private suspend fun waitFor(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, args: JSONObject,
        checkActive: () -> Unit,
    ): JSONObject {
        val wanted = args.optString("text")
        if (wanted.isBlank()) return error("Pass text to wait for on the secondary display.")
        val gone = args.optBoolean("gone")
        val timeout = args.optLong("timeout_ms", 5_000).coerceIn(100, 30_000)
        val observed = awaitGuiCondition(service.secondaryUiChanges, timeout, checkActive) {
            val root = ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0)
                ?: return@awaitGuiCondition false
            val found = root.findAccessibilityNodeInfosByText(wanted).any { it.isVisibleToUser && !sensitive(it) }
            ExperimentalPhoneWindows.owns(root, scope.displayId) && found != gone
        }
        return if (observed) text("Expected target text condition observed.") else error("Target text condition timed out.")
    }

    private suspend fun gesture(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, path: Path,
        duration: Long, checkActive: () -> Unit,
    ): Boolean = suspendCancellableCoroutine { continuation ->
        checkActive()
        val description = GestureDescription.Builder().setDisplayId(scope.displayId)
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration.coerceIn(1, GestureDescription.getMaxGestureDuration())))
            .build()
        val dispatched = service.dispatchGesture(description, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (continuation.isActive) continuation.resume(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (continuation.isActive) continuation.resume(false)
            }
        }, null)
        if (!dispatched && continuation.isActive) continuation.resume(false)
    }

    private fun inside(scope: ExperimentalPhoneSession.Scope, x: Float, y: Float): Boolean =
        x.isFinite() && y.isFinite() && x >= 0 && y >= 0 && x < scope.width && y < scope.height
    private fun sensitive(node: AccessibilityNodeInfo) = node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType)

    private fun launchable(context: Context) = context.packageManager
        .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
    private fun listApps(context: Context, filter: String): String =
        launchable(context).map { it.loadLabel(context.packageManager).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }.filter { filter.isBlank() || it.first.contains(filter, true) || it.second.contains(filter, true) }
            .sortedBy { it.first }.take(500).joinToString("\n") { "${it.first} — ${it.second}" }
    private fun resolveLaunch(context: Context, args: JSONObject): ComponentName? {
        val pkg = args.optString("package").trim()
        if (pkg.isNotEmpty()) return context.packageManager.getLaunchIntentForPackage(pkg)?.component
        val name = args.optString("name").trim()
        if (name.isEmpty()) return null
        val matches = launchable(context).filter { it.loadLabel(context.packageManager).toString().contains(name, true) }
        val exact = matches.singleOrNull { it.loadLabel(context.packageManager).toString().equals(name, true) }
        val selected = exact ?: matches.singleOrNull() ?: return null
        return ComponentName(selected.activityInfo.packageName, selected.activityInfo.name)
    }

    private fun text(message: String) = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
    private fun error(message: String) = text(message).put("isError", true)
    private val ACTIONS = setOf("android_tap", "android_swipe", "android_scroll", "android_type_text", "android_press_key", "android_global_action")
}
