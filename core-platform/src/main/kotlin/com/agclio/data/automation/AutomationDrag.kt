package com.agclio.data.automation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Resolve pixels and submit the continuation on the main thread against the same window. */
internal suspend fun runAutomationDrag(
    context: Context,
    service: AutomationAccessibilityService,
    args: JSONObject,
    checkActive: () -> Unit,
): JSONObject {
    fun unsupported(message: String) = AndroidAutomation.error(refusalMessage(PhoneRefusal.UNSUPPORTED_ACTION, message))
    val phase = args.optString("phase").trim().lowercase()
    if (phase != "down" && phase != "move" && phase != "up" && phase != "cancel") {
        return unsupported("Invalid drag phase. Use down, move, up, or cancel.")
    }
    val requestedId = args.optLong("gesture_id")
    if (phase != "down" && requestedId <= 0L) {
        return unsupported("android_drag($phase) requires the gesture_id returned by down.")
    }
    val cancel = phase == "cancel"
    val result = withContext(Dispatchers.Main.immediate) {
        checkActive()
        val engine = service.gestureEngine
        if (cancel) {
            val outcome = engine.dragPhaseAwait(requestedId, phase, 0f, 0f)
            return@withContext when (outcome) {
                GestureOutcome.COMPLETED -> AndroidAutomation.text("Ended active drag $requestedId. Verify the result on screen.")
                GestureOutcome.REJECTED -> unsupported("No matching active drag could be ended.")
                GestureOutcome.INTERRUPTED -> AndroidAutomation.gestureFailure(outcome, "Drag cancel")
            }
        }
        if (AutomationControl.foregroundReadGeneration(service) == null) {
            return@withContext AndroidAutomation.error(refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED,
                "Main display is off or locked. No drag input was sent."))
        }
        val (width, height) = AndroidAutomation.screenSize(context)
        val point = AndroidAutomation.frameGuard.resolveCoordinates(
            frameId = args.optString("frame_id").ifBlank { null },
            rawX = args.optDouble("x").toFloat(),
            rawY = args.optDouble("y").toFloat(),
            currentWindowGeneration = service.currentWindowGeneration(),
            screenWidth = width,
            screenHeight = height,
            imageCoordinates = args.optBoolean("image_coordinates"),
        )
        if (point is CoordResolution.Refused) return@withContext AndroidAutomation.error(point.message)
        point as CoordResolution.Valid
        val gestureId = if (phase == "down" && requestedId <= 0L) engine.allocateGestureId() else requestedId
        val outcome = engine.dragPhaseAwait(gestureId, phase, point.x, point.y)
        if (outcome == GestureOutcome.INTERRUPTED) return@withContext AndroidAutomation.gestureFailure(outcome, "Drag $phase")
        if (outcome != GestureOutcome.COMPLETED) {
            return@withContext AndroidAutomation.error("Drag $phase did not complete (gesture may no longer be active). Check the screen before retrying.")
        }
        AndroidAutomation.text("Drag $phase at ${point.x.toInt()},${point.y.toInt()} (gesture_id=$gestureId).")
    }
    if (!result.optBoolean("isError")) {
        if (phase == "up" || cancel) service.awaitIdle()
        checkActive()
    }
    return result
}
