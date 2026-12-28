package com.agclio.data.automation.background

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AndroidUiTreeRead
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.AutomationEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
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
        return error(reason ?: "The independent display is not ready. Check the experimental display setting. No main-screen fallback.")
    }

    suspend fun call(
        context: Context, name: String, args: JSONObject,
        owner: ExperimentalPhoneOwner, initial: ExperimentalPhoneSession.Scope,
        admitted: () -> Boolean, binary: ((ByteArray) -> Unit)?,
    ): JSONObject {
        val service = AutomationAccessibilityService.instance ?: return error("Accessibility service disconnected.")
        if (name == "android_batch") return error("Experimental display supports single scoped actions. Use the latest readback.")
        val mode = ExperimentalPhoneSession.modeGeneration
        var scope = initial
        fun valid(): Boolean = admitted() && ExperimentalPhoneSession.enabled &&
            ExperimentalPhoneSession.modeGeneration == mode &&
            scope.independent && scope.displayId != Display.DEFAULT_DISPLAY &&
            ExperimentalPhoneSession.isCurrent(scope) &&
            AutomationControl.automaticUiReadGeneration(service) != null
        return try {
            // Reuse phone admission/serialization. A launch deliberately changes the target scope;
            // bind the physical display generation, then adopt only the returned same-display receipt.
            AutomationControl.execute(service, name, args, {
                admitted() && ExperimentalPhoneSession.enabled && ExperimentalPhoneSession.modeGeneration == mode
            }) { control ->
                fun checkActive() {
                    control()
                    check(valid()) { "Independent display scope changed or phone locked; do not replay." }
                }
                checkActive()
                if (name == "android_get_status") return@execute text(JSONObject()
                    .put("mode", "experimental_independent_display").put("display_id", scope.displayId)
                    .put("width", scope.width).put("height", scope.height)
                    .put("foreground_package", if (scope.targetPackage.isBlank()) JSONObject.NULL else
                        ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0)?.packageName?.toString()
                            ?: JSONObject.NULL).toString())
                if (name == "android_get_device_info") return@execute text(com.agclio.data.automation.AndroidAutomation.deviceInfo(context, args.optString("sections"))
                    .put("operation_display", JSONObject().put("id", scope.displayId).put("width", scope.width).put("height", scope.height)).toString(2))
                if (name == "android_list_apps") return@execute text(listApps(context, args.optString("filter")))
                if (name == "android_launch_app") {
                    val component = resolveLaunch(context, args) ?: return@execute error("No launchable app matches the request.")
                    val launched = ExperimentalPhoneSession.launch(scope, component).getOrThrow()
                    check(launched.displayId == scope.displayId && launched.generation == scope.generation &&
                        launched.independent) { "Independent display changed during launch; do not replay." }
                    scope = launched
                    cache = null
                    checkActive()
                    val result = text("Opened ${component.packageName} on independent display #${scope.displayId}.")
                    if (args.optBoolean("include_final_snapshot", true)) {
                        appendReadback(service, scope, owner, result, ::checkActive)
                    }
                    return@execute result
                }
                if (scope.targetPackage.isBlank()) return@execute error("The independent display is empty. Open an app first.")
                val readTree = name == "android_get_ui_tree"
                // Only a full traversal benefits from descendant prefetch. Other actions still
                // validate the real active window and query any required target nodes normally.
                val roots = ExperimentalPhoneWindows.roots(service, scope.displayId,
                    readTree && args.optBoolean("all_windows"),
                    prefetch = if (readTree) AndroidUiTreeRead.PREFETCH else 0)
                val root = roots.firstOrNull() ?: return@execute error("No readable interactive window on the independent display.")
                val elements = cache?.takeIf { it.owner == owner && it.scope == scope } ?: ExperimentalPhoneElements(owner, scope)
                    .also { cache = it }
                val result = when (name) {
                    "android_get_ui_tree" -> {
                        val result = elements.read(roots, args)
                        check(roots.all { ExperimentalPhoneWindows.owns(it, scope.displayId) }) { "The target windows moved; read again." }
                        text(result)
                    }
                    "android_screenshot" -> {
                        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (focused != null && sensitive(focused)) return@execute error("Protected editor; manual takeover required.")
                        ExperimentalPhoneCapture.screenshot(service, scope, args, binary, ::checkActive)
                    }
                    "android_tap" -> tap(service, scope, root, elements, args, ::checkActive)
                    "android_swipe" -> {
                        swipe(service, scope, args.getDouble("x1").toFloat(), args.getDouble("y1").toFloat(),
                            args.getDouble("x2").toFloat(), args.getDouble("y2").toFloat(),
                            args.optLong("duration_ms", 300), ::checkActive)
                    }
                    "android_scroll" -> scroll(service, scope, root, elements, args, ::checkActive)
                    "android_type_text" -> type(scope, root, elements, args, ::checkActive)
                    "android_press_key" -> {
                        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (args.optString("key").uppercase().removePrefix("KEYCODE_") !in setOf("ENTER", "66") ||
                            focused == null || sensitive(focused) || !focused.isEditable) {
                            error("Only a target node's editor action is provided by the independent accessibility path.")
                        } else {
                            checkActive()
                            check(ExperimentalPhoneWindows.owns(focused, scope.displayId)) { "The editor moved out of the independent display." }
                            if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) text("Editor action sent.")
                            else error("The target editor refused Enter.")
                        }
                    }
                    "android_wait_for" -> waitFor(service, scope, args, ::checkActive)
                    else -> error("This Android operation has no independent-display implementation. It was not sent to the user's screen.")
                }
                checkActive()
                if (!result.optBoolean("isError") && name in ACTIONS) {
                    val expected = args.optString("expected_text")
                    if (expected.isNotBlank()) {
                        val verified = waitFor(service, scope, JSONObject().put("text", expected), ::checkActive)
                        if (verified.optBoolean("isError")) return@execute error("Action dispatched, target text not observed. Inspect before retrying.")
                    }
                    if (args.optBoolean("include_final_snapshot", true)) appendReadback(service, scope, owner, result, ::checkActive)
                }
                checkActive()
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private fun appendReadback(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        owner: ExperimentalPhoneOwner, result: JSONObject, checkActive: () -> Unit,
    ) {
        checkActive()
        val root = ExperimentalPhoneWindows.root(service, scope.displayId)
        val elements = cache?.takeIf { it.owner == owner && it.scope == scope } ?: ExperimentalPhoneElements(owner, scope)
            .also { cache = it }
        val value = root?.let {
            val result = elements.read(it, JSONObject().put("compact", true))
            if (ExperimentalPhoneWindows.owns(it, scope.displayId)) result else null
        }
            ?: "Action dispatched. Independent display readback unavailable. Do not replay."
        checkActive()
        result.getJSONArray("content").put(JSONObject().put("type", "text").put("text", value))
    }

    private suspend fun tap(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, root: AccessibilityNodeInfo,
        elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val long = args.optBoolean("long_press")
        val id = args.optString("element_id")
        val node = if (id.isNotBlank()) elements.find(root, id) ?: return error("Stale independent-display element. Read the target again.") else null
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
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, root: AccessibilityNodeInfo,
        elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val direction = args.getString("direction").lowercase()
        val id = args.optString("element_id")
        val specific = when (direction) {
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
            else -> return error("Unknown scroll direction.")
        }
        if (id.isNotBlank()) {
            val node = elements.find(root, id) ?: return error("Stale independent-display element.")
            val scrollable = generateSequence(node) { it.parent }.firstOrNull { it.isScrollable }
                ?: return error("The target element is not scrollable.")
            val fallback = if (direction == "down" || direction == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            checkActive()
            check(ExperimentalPhoneWindows.owns(scrollable, scope.displayId)) { "The scroll target moved out of the independent display." }
            val action = if (scrollable.actionList.any { it.id == specific.id }) specific.id else fallback
            return if (scrollable.performAction(action)) text("Target scrolled.") else error("The target refused scrolling.")
        }
        val d = args.optDouble("distance", 0.5).coerceIn(0.1, 0.9).toFloat()
        val cx = scope.width / 2f
        val cy = scope.height / 2f
        val (dx, dy) = when (direction) {
            "down" -> 0f to -cy * d
            "up" -> 0f to cy * d
            "right" -> -cx * d to 0f
            else -> cx * d to 0f
        }
        return swipe(service, scope, cx - dx, cy - dy, cx + dx, cy + dy, 350, checkActive)
    }

    private fun type(
        scope: ExperimentalPhoneSession.Scope, root: AccessibilityNodeInfo, elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val id = args.optString("element_id")
        val node = (if (id.isNotBlank()) elements.find(root, id) else root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
            ?: return error("No current editable target node.")
        // elements.find already refreshed the explicit node and validated its window.
        if ((id.isBlank() && !node.refresh()) || !node.isEditable || !node.isEnabled || sensitive(node))
            return error("The target editor is unavailable or protected.")
        val input = args.getString("text")
        if (input.isEmpty()) return error("No text to type.")
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val replacement = if (args.optBoolean("append")) existing + input else input
        checkActive()
        check(ExperimentalPhoneWindows.owns(node, scope.displayId)) { "The editor moved out of the independent display." }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replacement)
        })
        if (!ok) return error("The target editor refused SET_TEXT.")
        if (args.optBoolean("submit")) {
            checkActive()
            if (!ExperimentalPhoneWindows.owns(node, scope.displayId) ||
                !node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
                return error("Text was set; target declined Submit. Inspect before retrying.")
        }
        return text("Target text set without using the device's global keyboard.")
    }

    private suspend fun waitFor(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, args: JSONObject,
        checkActive: () -> Unit,
    ): JSONObject {
        val wanted = args.optString("text")
        if (wanted.isBlank()) return error("Give the expected text; independent display idle is not inferred from main-screen events.")
        val gone = args.optBoolean("gone")
        val timeout = args.optLong("timeout_ms", 5_000).coerceIn(100, 30_000)
        val observed = withTimeoutOrNull(timeout) {
            service.uiChanges.first {
                checkActive()
                val root = ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0) ?: return@first false
                val found = root.findAccessibilityNodeInfosByText(wanted).any { it.isVisibleToUser && !sensitive(it) }
                ExperimentalPhoneWindows.owns(root, scope.displayId) && found != gone
            }
            true
        } == true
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
    private val ACTIONS = setOf("android_tap", "android_swipe", "android_scroll", "android_type_text", "android_press_key")
}
