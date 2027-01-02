package com.agclio.data.automation.background

import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.graphics.Rect
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AndroidUiTreeRead
import com.agclio.data.automation.withTreeProfile
import com.agclio.data.automation.withFullViews
import com.agclio.data.automation.wantsActionTree
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.AutomationFrameGuard
import com.agclio.data.automation.AutomationGestureEngine
import com.agclio.data.automation.CoordResolution
import com.agclio.data.automation.GestureOutcome
import com.agclio.data.automation.PhoneAppMemory
import com.agclio.data.automation.PhoneRefusal
import com.agclio.data.automation.ScrollClaim
import com.agclio.data.automation.TapMode
import com.agclio.data.automation.scrollSwipeDurationMs
import com.agclio.data.automation.tapMode
import com.agclio.data.automation.awaitGuiCondition
import com.agclio.data.automation.awaitDisplaySettle
import com.agclio.data.automation.refusalMessage
import com.agclio.data.automation.resolveDisplayPage
import com.agclio.data.automation.runAutomationDrag
import com.agclio.data.automation.scrollNode
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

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
    internal val frameGuard = AutomationFrameGuard()
    @Volatile private var secondaryEngine: Pair<Triple<AutomationAccessibilityService, Int, Long>, AutomationGestureEngine>? = null

    internal fun invalidateFrames() {
        frameGuard.invalidate()
    }

    internal fun cancelSecondaryGesture() {
        secondaryEngine?.second?.cancel()
    }

    @Synchronized
    internal fun releaseDisplayState() {
        secondaryEngine?.second?.cancel()
        secondaryEngine = null
        frameGuard.invalidate()
    }

    @Synchronized
    private fun gestureEngineFor(
        service: AutomationAccessibilityService,
        scope: ExperimentalPhoneSession.Scope,
    ): AutomationGestureEngine {
        val key = Triple(service, scope.displayId, scope.generation)
        val existing = secondaryEngine
        if (existing != null && existing.first == key) return existing.second
        existing?.second?.cancel()
        val created = AutomationGestureEngine(
            svc = service,
            overlay = null,
            displayId = scope.displayId,
            boundsProvider = { Rect(0, 0, scope.width, scope.height) },
        )
        secondaryEngine = key to created
        return created
    }

    private fun gestureFailure(outcome: GestureOutcome, actionLabel: String): JSONObject =
        when (outcome) {
            GestureOutcome.INTERRUPTED -> error(refusalMessage(
                PhoneRefusal.HUMAN_TOUCH_INTERRUPT,
                "$actionLabel on secondary display was interrupted or paused. Read the display before acting again.",
            ))
            else -> error("$actionLabel on secondary display was not dispatched (display unavailable or another gesture is active).")
        }

    fun unavailable(): JSONObject {
        val reason = (ExperimentalPhoneSession.state.value as? ExperimentalPhoneSession.State.Failed)?.message
        return error((reason ?: "Secondary display is not ready.") +
            " No action was dispatched. Do not retry on the main display.")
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
                    check(validDisplay()) {
                        refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED, "Independent display scope changed or phone locked; do not replay.")
                    }
                }
                control()
                check(scope.independent && scope.displayId != Display.DEFAULT_DISPLAY &&
                    ExperimentalPhoneSession.isCurrent(scope) &&
                    AutomationControl.automaticUiReadGeneration(service) == epoch) {
                    refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED, "Independent display scope changed or phone locked; do not replay.")
                }
                if (name == "android_get_status") return@execute text(JSONObject()
                    .put("mode", "secondary_display").put("display_id", scope.displayId)
                    .put("width", scope.width).put("height", scope.height)
                    .put("window_generation", service.currentSecondaryWindowGeneration())
                    .put("active_drag", secondaryEngine?.takeIf {
                        it.first == Triple(service, scope.displayId, scope.generation)
                    }?.second?.hasActiveTouch() == true)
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
                    val wantScreenshot = args.optBoolean("include_final_screenshot", false)
                    val wantSnapshot = wantsActionTree(args)
                    val expected = args.optString("expected_text")
                    if (expected.isNotBlank()) {
                        val verified = waitFor(service, scope, JSONObject().put("text", expected), ::checkActive)
                        if (verified.optBoolean("isError")) return error("Action dispatched. Inspect the display to verify the result.")
                        result.getJSONArray("content").put(JSONObject().put("type", "text").put("text", "Expected text observed."))
                    } else if (settleFrom != null && (wantSnapshot || wantScreenshot)) {
                        // Brief event-driven settle so readback/screenshot captures page transitions instead of stale pre-action UI.
                        awaitDisplaySettle(service.secondaryDisplayChanges, settleFrom)
                        checkActive()
                    }
                    if (wantSnapshot) appendReadback(service, currentElements(), result, args.optString("since_snapshot").ifBlank { null })
                    if (wantScreenshot) {
                        val shot = try {
                            ExperimentalPhoneCapture.screenshot(service, scope, JSONObject(), binary, ::checkActive)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (blocked: ExperimentalPhoneCapture.ProtectedEditor) {
                            text(blocked.message.orEmpty())
                        } catch (_: Exception) {
                            text("Screenshot unavailable after action; call android_screenshot to inspect.")
                        }
                        val items = shot.getJSONArray("content")
                        val target = result.getJSONArray("content")
                        for (i in 0 until items.length()) target.put(items.get(i))
                    }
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
                    cancelSecondaryGesture()
                    frameGuard.invalidate()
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
                    val (pkg, tree) = withTreeProfile(service, args) {
                        val timing = AndroidUiTreeRead(args.optString("tree_profile"), service.secondaryDisplayChanges)
                        val roots = ExperimentalPhoneWindows.roots(service, scope.displayId, args.optBoolean("all_windows"))
                        roots.firstOrNull()?.packageName?.toString() to elements.read(roots, args, timing, service.currentSecondaryWindowGeneration(), service.secondaryDisplayChanges)
                    }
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
                    "android_screenshot" -> ExperimentalPhoneCapture.screenshot(service, scope, args, binary, ::checkActive)
                    "android_tap" -> tap(service, scope, ::activeRoot, elements, args, ::checkActive)
                    "android_swipe" -> swipe(service, scope, args, ::checkActive)
                    "android_drag" -> runAutomationDrag(
                        args, { gestureEngineFor(service, scope) }, frameGuard, { scope.width to scope.height },
                        service::currentSecondaryWindowGeneration, ::checkActive,
                        displaySuffix = " on independent display",
                    )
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
        result: JSONObject, since: String?,
    ) {
        val timing = AndroidUiTreeRead(changes = service.secondaryDisplayChanges)
        val value = try {
            ExperimentalPhoneWindows.root(service, elements.scope.displayId)?.let { elements.readback(it, timing, since, service.currentSecondaryWindowGeneration(), service.secondaryDisplayChanges) }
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
        val mode = tapMode(args)
        val long = mode == TapMode.LONG
        val doubleTap = mode == TapMode.DOUBLE
        val id = args.optString("element_id").trim()
        val node = if (id.isNotBlank()) {
            val root = activeRoot() ?: return error("No active window on the secondary display. Call android_launch_app or android_open_intent.")
            val found = elements.find(root, id) ?: return error(refusalMessage(
                PhoneRefusal.STALE_ELEMENT,
                "Stale independent-display element $id. Read android_get_ui_tree(compact=true) again.",
            ))
            elements.verifyElement(id, found)?.let { return error(it) }
            found
        } else null
        val target = if (doubleTap) null else node?.let { generateSequence(it) { n -> n.parent }.firstOrNull { n -> if (long) n.isLongClickable else n.isClickable } }
        if (doubleTap && node != null && !ExperimentalPhoneWindows.owns(node, scope.displayId)) {
            return error("The target moved out of the independent display.")
        }
        if (target != null) {
            checkActive()
            check(ExperimentalPhoneWindows.owns(target, scope.displayId)) { "The target moved out of the independent display." }
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            if (target.performAction(action)) return text("Target node tapped.")
        }
        val (x, y) = if (node != null) {
            val bounds = Rect().also(node::getBoundsInScreen)
            val resolved = frameGuard.resolveCoordinates(
                frameId = null,
                rawX = bounds.exactCenterX(),
                rawY = bounds.exactCenterY(),
                currentWindowGeneration = service.currentSecondaryWindowGeneration(),
                screenWidth = scope.width,
                screenHeight = scope.height,
                imageCoordinates = false,
            )
            if (resolved is CoordResolution.Refused) return error(resolved.message)
            val pt = resolved as CoordResolution.Valid
            pt.x to pt.y
        } else {
            if (!args.has("x") || !args.has("y")) return error("Give element_id, or x and y.")
            val resolved = frameGuard.resolveCoordinates(
                frameId = args.optString("frame_id").ifBlank { null },
                rawX = args.getDouble("x").toFloat(),
                rawY = args.getDouble("y").toFloat(),
                currentWindowGeneration = service.currentSecondaryWindowGeneration(),
                screenWidth = scope.width,
                screenHeight = scope.height,
                imageCoordinates = args.optBoolean("image_coordinates"),
            )
            if (resolved is CoordResolution.Refused) return error(resolved.message)
            val pt = resolved as CoordResolution.Valid
            pt.x to pt.y
        }
        checkActive()
        when (ExperimentalPhoneSession.injectTap(scope, x, y, longPress = long, doubleTap = doubleTap)) {
            ExperimentalPhoneSession.DirectTouchOutcome.COMPLETED ->
                return text("${if (doubleTap) "Double-tapped" else "Tapped"} independent display at ${x.toInt()},${y.toInt()}.")
            ExperimentalPhoneSession.DirectTouchOutcome.FAILED ->
                return error("Touch outcome unconfirmed. Inspect the display. Do not replay.")
            ExperimentalPhoneSession.DirectTouchOutcome.FALLBACK -> Unit
        }
        checkActive()
        val outcome = gestureEngineFor(service, scope).tapAwait(x, y, longPress = long, doubleTap = doubleTap)
        if (doubleTap && outcome == GestureOutcome.REJECTED) return error("Double tap unconfirmed. Inspect the display. Do not replay.")
        if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Tap")
        return text("${if (doubleTap) "Double-tapped" else "Tapped"} independent display at ${x.toInt()},${y.toInt()}.")
    }

    private suspend fun swipe(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val frameId = args.optString("frame_id").ifBlank { null }
        val imgCoords = args.optBoolean("image_coordinates")
        val winGen = service.currentSecondaryWindowGeneration()
        val start = frameGuard.resolveCoordinates(
            frameId, args.getDouble("x1").toFloat(), args.getDouble("y1").toFloat(), winGen, scope.width, scope.height, imgCoords,
        )
        if (start is CoordResolution.Refused) return error(start.message)
        val end = frameGuard.resolveCoordinates(
            frameId, args.getDouble("x2").toFloat(), args.getDouble("y2").toFloat(), winGen, scope.width, scope.height, imgCoords,
        )
        if (end is CoordResolution.Refused) return error(end.message)
        val s = start as CoordResolution.Valid
        val e = end as CoordResolution.Valid
        val duration = args.optLong("duration_ms", 300)
        checkActive()
        when (ExperimentalPhoneSession.injectSwipe(scope, s.x, s.y, e.x, e.y, duration)) {
            ExperimentalPhoneSession.DirectTouchOutcome.COMPLETED ->
                return text("Swiped independent display.")
            ExperimentalPhoneSession.DirectTouchOutcome.FAILED ->
                return error("Swipe outcome unconfirmed. Inspect the display. Do not replay.")
            ExperimentalPhoneSession.DirectTouchOutcome.FALLBACK -> Unit
        }
        checkActive()
        val outcome = gestureEngineFor(service, scope).swipeAwait(s.x, s.y, e.x, e.y, duration)
        if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Swipe")
        return text("Swiped independent display.")
    }

    private suspend fun scroll(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope, activeRoot: () -> AccessibilityNodeInfo?,
        elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val direction = args.getString("direction").lowercase()
        val id = args.optString("element_id").trim()
        if (id.isNotBlank()) {
            val root = activeRoot() ?: return error("No active window on the secondary display. Call android_launch_app or android_open_intent.")
            val node = elements.find(root, id) ?: return error(refusalMessage(
                PhoneRefusal.STALE_ELEMENT,
                "Stale independent-display element $id. Read android_get_ui_tree(compact=true) again.",
            ))
            elements.verifyElement(id, node)?.let { return error(it) }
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
        val (dx, dy) = when (direction) {
            "down" -> 0f to -scope.height * d
            "up" -> 0f to scope.height * d
            "right" -> -scope.width * d to 0f
            "left" -> scope.width * d to 0f
            else -> return error(refusalMessage(PhoneRefusal.UNSUPPORTED_ACTION, "Unknown scroll direction \"$direction\"."))
        }
        val frameId = args.optString("frame_id").ifBlank { null }
        val claim = frameGuard.claimScroll(frameId, service.currentSecondaryWindowGeneration(), scope.width, scope.height)
        if (claim is ScrollClaim.Refused) return error(claim.message)
        val originX = (scope.width / 2f) - dx / 2f
        val originY = (scope.height / 2f) - dy / 2f
        val swipePts = AutomationFrameGuard.clampedScrollSwipe(originX, originY, dx, dy, scope.width, scope.height)
            ?: return error(refusalMessage(PhoneRefusal.OUT_OF_BOUNDS, "Unable to compute in-bounds scroll swipe."))
        val durationMs = scrollSwipeDurationMs(args)
        checkActive()
        when (ExperimentalPhoneSession.injectSwipe(scope, swipePts.fromX, swipePts.fromY, swipePts.toX, swipePts.toY, durationMs)) {
            ExperimentalPhoneSession.DirectTouchOutcome.COMPLETED ->
                return text("Scrolled independent display $direction.")
            ExperimentalPhoneSession.DirectTouchOutcome.FAILED ->
                return error("Scroll outcome unconfirmed. Inspect the display. Do not replay.")
            ExperimentalPhoneSession.DirectTouchOutcome.FALLBACK -> Unit
        }
        checkActive()
        val outcome = gestureEngineFor(service, scope).swipeAwait(swipePts.fromX, swipePts.fromY, swipePts.toX, swipePts.toY, durationMs)
        if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Scroll swipe")
        return text("Scrolled independent display $direction.")
    }

    private fun type(
        root: AccessibilityNodeInfo, elements: ExperimentalPhoneElements, args: JSONObject, checkActive: () -> Unit,
    ): JSONObject {
        val id = args.optString("element_id").trim()
        val node = if (id.isNotBlank()) {
            val found = elements.find(root, id) ?: return error(refusalMessage(
                PhoneRefusal.STALE_ELEMENT,
                "Stale independent-display element $id. Read android_get_ui_tree(compact=true) again.",
            ))
            elements.verifyElement(id, found)?.let { return error(it) }
            found
        } else {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return error("No current editable target node.")
        }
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
        val observed = withFullViews(service) {
            awaitGuiCondition(service.secondaryUiChanges, timeout, checkActive) {
                val root = ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0)
                    ?: return@awaitGuiCondition false
                val found = root.findAccessibilityNodeInfosByText(wanted).any { it.isVisibleToUser && !sensitive(it) }
                ExperimentalPhoneWindows.owns(root, scope.displayId) && found != gone
            }
        }
        return if (observed) text("Expected target text condition observed.") else error("Target text condition timed out.")
    }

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
