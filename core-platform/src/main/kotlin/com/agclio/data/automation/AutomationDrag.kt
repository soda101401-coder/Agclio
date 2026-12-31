package com.agclio.data.automation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One guarded continuation path for both display modes. Resolve and dispatch on the main thread. */
internal suspend fun runAutomationDrag(
    args: JSONObject,
    engine: () -> AutomationGestureEngine,
    frameGuard: AutomationFrameGuard,
    screenSize: () -> Pair<Int, Int>,
    windowGeneration: () -> Long,
    checkActive: () -> Unit,
    readReady: () -> Boolean = { true },
    awaitIdle: suspend () -> Unit = {},
    displaySuffix: String = "",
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
        val selected = engine()
        if (cancel) {
            val outcome = selected.dragPhaseAwait(requestedId, phase, 0f, 0f)
            return@withContext when (outcome) {
                GestureOutcome.COMPLETED -> AndroidAutomation.text("Ended active drag $requestedId$displaySuffix. Verify the result on screen.")
                GestureOutcome.REJECTED -> unsupported("No matching active drag could be ended.")
                GestureOutcome.INTERRUPTED -> AndroidAutomation.gestureFailure(outcome, "Drag cancel")
            }
        }
        if (!readReady()) {
            return@withContext AndroidAutomation.error(refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED,
                "Main display is off or locked. No drag input was sent."))
        }
        val (width, height) = screenSize()
        val point = frameGuard.resolveCoordinates(
            frameId = args.optString("frame_id").ifBlank { null },
            rawX = args.optDouble("x").toFloat(),
            rawY = args.optDouble("y").toFloat(),
            currentWindowGeneration = windowGeneration(),
            screenWidth = width,
            screenHeight = height,
            imageCoordinates = args.optBoolean("image_coordinates"),
        )
        if (point is CoordResolution.Refused) return@withContext AndroidAutomation.error(point.message)
        point as CoordResolution.Valid
        val gestureId = if (phase == "down" && requestedId <= 0L) selected.allocateGestureId() else requestedId
        val outcome = selected.dragPhaseAwait(gestureId, phase, point.x, point.y)
        if (outcome == GestureOutcome.INTERRUPTED) return@withContext AndroidAutomation.gestureFailure(outcome, "Drag $phase")
        if (outcome != GestureOutcome.COMPLETED) {
            return@withContext AndroidAutomation.error("Drag $phase did not complete (gesture may no longer be active). Check the screen before retrying.")
        }
        AndroidAutomation.text("Drag $phase at ${point.x.toInt()},${point.y.toInt()} (gesture_id=$gestureId)$displaySuffix.")
    }
    if (!result.optBoolean("isError")) {
        if (phase == "up" || cancel) awaitIdle()
        checkActive()
    }
    return result
}
