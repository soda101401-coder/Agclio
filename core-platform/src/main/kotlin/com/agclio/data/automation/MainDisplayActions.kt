package com.agclio.data.automation

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AndroidAutomation.element
import com.agclio.data.automation.AndroidAutomation.error
import com.agclio.data.automation.AndroidAutomation.foreground
import com.agclio.data.automation.AndroidAutomation.frameGuard
import com.agclio.data.automation.AndroidAutomation.gestureFailure
import com.agclio.data.automation.AndroidAutomation.screenSize
import com.agclio.data.automation.AndroidAutomation.text
import com.agclio.data.automation.AndroidAutomation.verifyElementSnapshot
import org.json.JSONObject

/** Single main-display actions. The caller owns authorization and final readback. */
internal object MainDisplayActions {
    private fun staleElement(id: String) = error(
        refusalMessage(PhoneRefusal.STALE_ELEMENT, "Element $id isn't in the latest UI tree (the screen changed). Call android_get_ui_tree again.")
    )

    private suspend fun tapAt(svc: AutomationAccessibilityService, x: Float, y: Float, mode: TapMode): JSONObject? {
        val outcome = svc.gestureEngine.tapAwait(x, y, longPress = mode == TapMode.LONG, doubleTap = mode == TapMode.DOUBLE)
        if (outcome == GestureOutcome.COMPLETED) return null
        if (mode == TapMode.DOUBLE && outcome == GestureOutcome.REJECTED) return error("Double tap unconfirmed. Inspect the display. Do not replay.")
        return gestureFailure(outcome, "Tap")
    }

    suspend fun tap(context: Context, svc: AutomationAccessibilityService, args: JSONObject, settle: Boolean = true): JSONObject {
        val mode = tapMode(args)
        val long = mode == TapMode.LONG
        val doubleTap = mode == TapMode.DOUBLE
        val (id, node) = element(svc, args)
        val before = svc.mainDisplayChanges.value
        val what: String
        if (id != null) {
            node ?: return staleElement(id)
            verifyElementSnapshot(id, node)?.let { return it }
            val r = Rect().also { node.getBoundsInScreen(it) }
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            val target = if (doubleTap) null else generateSequence(node) { it.parent }.firstOrNull { if (long) it.isLongClickable else it.isClickable }
            if (target?.performAction(action) == true) {
                svc.overlay.showPointer(r.exactCenterX(), r.exactCenterY(), pulse = true)
            } else {
                // Not clickable through accessibility (custom views, games): touch its center instead
                tapAt(svc, r.exactCenterX(), r.exactCenterY(), mode)?.let { return it }
            }
            what = id
        } else {
            if (!args.has("x") || !args.has("y")) return error("Give element_id, or x and y.")
            val (w, h) = screenSize(context)
            val resolved = frameGuard.resolveCoordinates(
                frameId = args.optString("frame_id").ifBlank { null },
                rawX = args.getDouble("x").toFloat(),
                rawY = args.getDouble("y").toFloat(),
                currentWindowGeneration = svc.currentWindowGeneration(),
                screenWidth = w,
                screenHeight = h,
                imageCoordinates = args.optBoolean("image_coordinates"),
            )
            if (resolved is CoordResolution.Refused) return error(resolved.message)
            val pt = resolved as CoordResolution.Valid
            tapAt(svc, pt.x, pt.y, mode)?.let { return it }
            what = "${pt.x.toInt()},${pt.y.toInt()}"
        }
        if (settle) svc.awaitMotionIdle(before)
        return text("${if (long) "Long-pressed" else if (doubleTap) "Double-tapped" else "Tapped"} $what. ${foreground(svc)}")
    }

    suspend fun typeText(svc: AutomationAccessibilityService, args: JSONObject, settle: Boolean = true): JSONObject {
        val (id, node) = element(svc, args)
        if (id != null) {
            node ?: return staleElement(id)
            verifyElementSnapshot(id, node)?.let { return it }
        }
        val input = args.getString("text")
        val append = args.optBoolean("append")
        val submit = args.optBoolean("submit")
        val safeTarget = svc.resolveSafeTarget(allowSelfPackage = true)
        if (node != null && (node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType))) {
            return error("Refusing to type into a password field.")
        }
        val before = svc.mainDisplayChanges.value
        val ok = AutomationEditor.commitText(
            svc = svc,
            text = input,
            target = safeTarget,
            explicitNode = node,
            replaceExisting = !append,
            submit = submit,
        )
        if (!ok) {
            return error("No editable text field accepted text (password fields are blocked). Tap an input field first, or pass element_id.")
        }
        val note = if (submit) " Submitted." else ""
        if (settle) svc.awaitMotionIdle(before)
        return text("Typed.$note ${foreground(svc)}")
    }

    suspend fun scroll(
        context: Context, svc: AutomationAccessibilityService, args: JSONObject, settle: Boolean,
    ): JSONObject {
        val direction = args.getString("direction").lowercase()
        val (id, node) = element(svc, args)
        if (id != null) {
            node ?: return staleElement(id)
            verifyElementSnapshot(id, node)?.let { return it }
            val scrollable = generateSequence(node) { it.parent }.firstOrNull { it.isScrollable }
                ?: return error("$id isn't inside anything scrollable. Omit element_id to swipe instead.")
            val before = svc.mainDisplayChanges.value
            val ok = scrollable.scrollNode(direction) { AndroidUiTreeRead.ownsElement(svc, scrollable) }
            if (ok && settle) svc.awaitMotionIdle(before)
            return if (ok) text("Scrolled $direction.") else error("It can't scroll $direction any further.")
        }
        val (w, h) = screenSize(context)
        val d = args.optDouble("distance", 0.5).coerceIn(0.1, 0.9).toFloat()
        // Swipe opposite to the direction of travel: to see content below, the finger moves up
        val (dx, dy) = when (direction) {
            "down" -> 0f to -h * d
            "up" -> 0f to h * d
            "right" -> -w * d to 0f
            "left" -> w * d to 0f
            else -> return error(refusalMessage(PhoneRefusal.UNSUPPORTED_ACTION, "Unknown scroll direction \"$direction\"."))
        }
        val frameId = args.optString("frame_id").ifBlank { null }
        val claim = frameGuard.claimScroll(frameId, svc.currentWindowGeneration(), w, h)
        if (claim is ScrollClaim.Refused) return error(claim.message)
        val originX = (w / 2f) - dx / 2f
        val originY = (h / 2f) - dy / 2f
        val swipe = AutomationFrameGuard.clampedScrollSwipe(originX, originY, dx, dy, w, h)
            ?: return error(refusalMessage(PhoneRefusal.OUT_OF_BOUNDS, "Unable to compute in-bounds scroll swipe."))
        val before = svc.mainDisplayChanges.value
        val outcome = svc.gestureEngine.swipeAwait(swipe.fromX, swipe.fromY, swipe.toX, swipe.toY, scrollSwipeDurationMs(args))
        if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Scroll swipe")
        if (settle) svc.awaitMotionIdle(before)
        return text("Scrolled $direction.")
    }

    suspend fun swipe(
        context: Context, svc: AutomationAccessibilityService, args: JSONObject, settle: Boolean,
    ): JSONObject {
        val (w, h) = screenSize(context)
        val frameId = args.optString("frame_id").ifBlank { null }
        val imgCoords = args.optBoolean("image_coordinates")
        val winGen = svc.currentWindowGeneration()
        val start = frameGuard.resolveCoordinates(
            frameId, args.getDouble("x1").toFloat(), args.getDouble("y1").toFloat(), winGen, w, h, imgCoords,
        )
        if (start is CoordResolution.Refused) return error(start.message)
        val end = frameGuard.resolveCoordinates(
            frameId, args.getDouble("x2").toFloat(), args.getDouble("y2").toFloat(), winGen, w, h, imgCoords,
        )
        if (end is CoordResolution.Refused) return error(end.message)
        val s = start as CoordResolution.Valid
        val e = end as CoordResolution.Valid
        val dur = args.optLong("duration_ms", 300)
        val before = svc.mainDisplayChanges.value
        val outcome = svc.gestureEngine.swipeAwait(s.x, s.y, e.x, e.y, dur)
        if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Swipe")
        if (settle) svc.awaitMotionIdle(before)
        return text("Swiped. ${foreground(svc)}")
    }
}
