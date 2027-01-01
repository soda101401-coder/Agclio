package com.agclio.data.automation

import android.content.Context
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Marks never perform a click. Only attach to the verified main window. */
internal suspend fun annotatePhone(
    context: Context, service: AutomationAccessibilityService, args: JSONObject, checkActive: () -> Unit,
): JSONObject = withContext(Dispatchers.Main.immediate) {
    checkActive()
    val action = args.getString("action")
    if (action == "clear") {
        service.clearGuidance()
        return@withContext AndroidAutomation.text("Cleared annotations.")
    }
    val generation = service.currentWindowGeneration()
    val target = service.resolveSafeTarget(allowSelfPackage = true)
        ?: return@withContext AndroidAutomation.error("No eligible main window for annotations.")
    val (w, h) = AndroidAutomation.screenSize(context)
    val frameId = args.optString("frame_id").trim().ifEmpty { null }
    val image = args.optBoolean("image_coordinates")
    val message = args.optString("text").trim()
    require(message.length <= 160 && (message.isNotBlank() || action !in listOf("label", "announce"))) {
        "Use a short label or announcement (1–160 characters)."
    }
    fun resolve(x: Double, y: Double): CoordResolution.Valid {
        val result = AndroidAutomation.frameGuard.resolveCoordinates(frameId, x.toFloat(), y.toFloat(), generation, w, h, image)
        if (result is CoordResolution.Refused) error(result.message)
        return result as CoordResolution.Valid
    }
    val points = when (action) {
        "announce" -> intArrayOf()
        "draw" -> {
            val path = args.getJSONArray("points")
            require(path.length() in 4..512 && path.length() % 2 == 0) { "Use 2 to 256 x,y pairs." }
            IntArray(path.length()).also { out ->
                for (i in out.indices step 2) {
                    val point = resolve(path.getDouble(i), path.getDouble(i + 1))
                    out[i] = point.x.roundToInt()
                    out[i + 1] = point.y.roundToInt()
                }
            }
        }
        "circle", "pointer", "label" -> {
            val (id, node) = AndroidAutomation.element(service, args)
            val center = if (id == null) resolve(args.getDouble("x"), args.getDouble("y")) else {
                require(!image && frameId == null) { "Use an element ID or frame coordinates." }
                if (node == null || node.windowId != target.windowId || node.isPassword ||
                    AutomationEditor.isSensitiveInputType(node.inputType)) {
                    return@withContext AndroidAutomation.error(refusalMessage(PhoneRefusal.STALE_ELEMENT, "Read a fresh target."))
                }
                AndroidAutomation.verifyElementSnapshot(id, node)?.let { return@withContext it }
                val bounds = Rect().also(node::getBoundsInScreen)
                resolve(bounds.exactCenterX().toDouble(), bounds.exactCenterY().toDouble())
            }
            if (action == "circle") {
                val radius = args.optDouble("radius", w / 12.0)
                require(radius in 1.0..maxOf(w, h).toDouble()) { "Invalid circle radius." }
                circlePath(center.x, center.y, radius)
            } else intArrayOf(center.x.roundToInt(), center.y.roundToInt())
        }
        else -> return@withContext AndroidAutomation.error("Unknown annotation action.")
    }
    checkActive()
    check(generation == service.currentWindowGeneration()) { "Window changed before drawing." }
    val shown = service.overlay.guide(action, points, w, h, args.optString("color", "red"), message)
    if (shown) AndroidAutomation.text("Main display annotation shown. No input sent.")
    else AndroidAutomation.error("Could not attach the annotation overlay.")
}

internal fun circlePath(x: Float, y: Float, radius: Double) = IntArray(2 * 49) { i ->
    val angle = (i / 2) * PI / 24.0
    (if (i % 2 == 0) x + radius * cos(angle) else y + radius * sin(angle)).roundToInt()
}
