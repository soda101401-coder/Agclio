package com.agclio.ui.designsystem

import com.agclio.theme.DsPopupTriggerState
import com.agclio.theme.dsJellyPopupRebound
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The source describes paint ownership, not the placement or action semantics of the menu. */
enum class DsPopupSourceKind {
    CONTROL, BARE, DETACHED;
    internal val hasVisualSource: Boolean get() = this != DETACHED
}

/** Keep the existing click/semantics and share the original pointer with the actual menu. */
@Composable
fun Modifier.dsPopupMenuTrigger(
    expanded: Boolean,
    trigger: DsPopupTriggerState,
    onOpen: () -> Unit,
    enabled: Boolean = true,
    kind: DsPopupSourceKind = DsPopupSourceKind.CONTROL,
): Modifier = dsPopupAnchorCarry(
    state = trigger.dragSelection, enabled = enabled, openImmediately = true, onOpen = onOpen,
).dsJellyPopupRebound(expanded = expanded, trigger = trigger, kind = kind)

/** The real visible control's draw layer, left in its original layout and hit target. */
class DsFluidPopupTrigger internal constructor(internal val layer: GraphicsLayer, internal val kind: DsPopupSourceKind) {
    internal var bounds by mutableStateOf<IntRect?>(null)
    internal var recorded by mutableStateOf(false)
    internal var represented by mutableStateOf(false)
    internal var takenOver by mutableStateOf(false)
    internal var activePart by mutableStateOf<IntRect?>(null)
    internal var remapTouches = false
    internal var hitMap: PopupFluidHitMap? = null
    val retainsPopup: Boolean get() = represented

    /** Maps carried touch in the current drawing back to the ordinary menu layout. */
    fun mapCarriedTouch(point: Offset?): Offset? =
        if (point == null || !remapTouches) point else hitMap?.map(point)
}

@Composable
fun rememberDsFluidPopupTrigger(kind: DsPopupSourceKind = DsPopupSourceKind.CONTROL): DsFluidPopupTrigger {
    val layer = rememberGraphicsLayer()
    return remember(layer, kind) { DsFluidPopupTrigger(layer, kind) }
}

@Composable
fun Modifier.dsFluidPopupTrigger(trigger: DsFluidPopupTrigger, enabled: Boolean = true): Modifier {
    if (!enabled) return this
    DisposableEffect(trigger) {
        onDispose {
            trigger.bounds = null
            trigger.recorded = false
            trigger.represented = false
            trigger.takenOver = false
            trigger.activePart = null
            trigger.remapTouches = false
            trigger.hitMap = null
        }
    }
    return onGloballyPositioned { coordinates ->
        val p = coordinates.positionInWindow()
        val x = p.x.roundToInt()
        val y = p.y.roundToInt()
        trigger.bounds = IntRect(x, y, x + coordinates.size.width, y + coordinates.size.height)
    }.drawWithContent {
        // Always record the latest control appearance; hide it in the host window once the popup
        // window has committed its first frame so there is neither an empty hole nor a double-button ghost.
        trigger.layer.record { this@drawWithContent.drawContent() }
        trigger.layer.alpha = 1f
        if (!trigger.takenOver) {
            drawLayer(trigger.layer)
        } else {
            val whole = trigger.bounds
            val part = trigger.activePart
            if (whole != null && part != null && whole != part) {
                clipRect(
                    (part.left - whole.left).toFloat(), (part.top - whole.top).toFloat(),
                    (part.right - whole.left).toFloat(), (part.bottom - whole.top).toFloat(),
                    clipOp = ClipOp.Difference,
                ) { drawLayer(trigger.layer) }
            }
        }
        if (!trigger.recorded) trigger.recorded = true
    }
}

internal data class PopupFluidSpace(val top: Int, val bottom: Int) {
    val vertical get() = top + bottom
    companion object { val None = PopupFluidSpace(0, 0) }

    fun bodySize(size: IntSize) = IntSize(size.width, (size.height - vertical).coerceAtLeast(0))
    fun windowOffset(bodyOffset: IntOffset) = IntOffset(bodyOffset.x, bodyOffset.y - top)
}

internal data class PopupFluidPlacement(val control: Rect, val body: Rect, val origin: IntOffset, val sourceBounds: Rect? = control)

internal data class PopupFluidHitMap(val from: Rect, val to: Rect, val screen: Offset) {
    fun map(screenPoint: Offset): Offset? {
        val local = screenPoint - screen
        if (!from.contains(local)) return null
        val scale = from.width / to.width.coerceAtLeast(1f)
        return screen + to.topLeft + (local - from.topLeft) / scale.coerceAtLeast(.01f)
    }
}

internal data class PopupFluidSample(
    val pose: PopupFluidPose,
    val origin: IntOffset,
    val handoff: PopupFluidHandoff? = null,
) {
    private fun offsetTo(target: IntOffset) =
        Offset((origin.x - target.x).toFloat(), (origin.y - target.y).toFloat())

    fun at(target: IntOffset): PopupFluidPose {
        val delta = offsetTo(target)
        return pose.copy(platter = pose.platter.translate(delta), drop = pose.drop.translate(delta))
    }

    fun handoffAt(target: IntOffset): PopupFluidHandoff? = handoff?.translate(offsetTo(target))
}

internal fun popupFluidPlacement(
    source: IntRect?,
    realWindow: IntOffset,
    bodySize: IntSize,
    space: PopupFluidSpace,
    shadow: Int,
    kind: DsPopupSourceKind = DsPopupSourceKind.CONTROL,
    density: Float = 1f,
    capsuleHeight: Float = 40f,
): PopupFluidPlacement? {
    if (bodySize.width <= shadow * 2 || bodySize.height <= shadow * 2) return null
    val body = Rect(shadow.toFloat(), (space.top + shadow).toFloat(),
        (bodySize.width - shadow).toFloat(), (space.top + bodySize.height - shadow).toFloat())
    if (kind == DsPopupSourceKind.DETACHED) {
        // A self-contained shell, not an invented button: the popup contracts at its own center.
        return PopupFluidPlacement(popupFluidOwnCapsule(body, capsuleHeight), body, realWindow, null)
    }
    if (source == null || source.width <= 0 || source.height <= 0) return null
    val actual = Rect((source.left - realWindow.x).toFloat(), (source.top - realWindow.y).toFloat(),
        (source.right - realWindow.x).toFloat(), (source.bottom - realWindow.y).toFloat())
    val geometry = if (kind == DsPopupSourceKind.BARE) popupFluidBareBounds(actual, body, density) else actual
    return PopupFluidPlacement(geometry, body, realWindow, actual)
}

/** Mark out roomy glass around an unpainted value/row, without changing its actual hit box. */
internal fun popupFluidBareBounds(actual: Rect, body: Rect, density: Float): Rect {
    val paddingX = min(8f * density, ((body.width - actual.width) / 2f).coerceAtLeast(0f))
    val paddingY = min(4f * density, ((body.height - actual.height) / 2f).coerceAtLeast(0f))
    return Rect(actual.left - paddingX, actual.top - paddingY, actual.right + paddingX, actual.bottom + paddingY)
}

internal fun popupFluidOwnCapsule(body: Rect, height: Float): Rect {
    val h = min(body.height, min(body.width, height.coerceAtLeast(1f)))
    val w = min(body.width, max(h, body.width * .5f))
    return Rect(body.center.x - w / 2f, body.center.y - h / 2f,
        body.center.x + w / 2f, body.center.y + h / 2f)
}

/** Inverse of the bare envelope: the returning glyph must land at the original source bounds. */
internal fun popupFluidSourceGlyphBounds(drop: Rect, control: Rect, actual: Rect?): Rect? {
    if (actual == null || control.isEmpty) return null
    if (actual == control) return drop
    val sx = drop.width / control.width
    val sy = drop.height / control.height
    val left = drop.left + (actual.left - control.left) * sx
    val top = drop.top + (actual.top - control.top) * sy
    return Rect(left, top, left + actual.width * sx, top + actual.height * sy)
}

/** Layout placement only. No graphics capture, hit area or visual anchor is created. */
@Composable
internal fun rememberDetachedPopupLayoutBounds(): IntRect? {
    var bounds by remember { mutableStateOf<IntRect?>(null) }
    Spacer(Modifier.onGloballyPositioned { coordinates ->
        val parent = coordinates.parentLayoutCoordinates ?: coordinates
        if (!parent.isAttached) return@onGloballyPositioned
        val origin = parent.positionInWindow()
        if (!origin.x.isFinite() || !origin.y.isFinite()) return@onGloballyPositioned
        val x = origin.x.roundToInt()
        val y = origin.y.roundToInt()
        bounds = IntRect(x, y, x + parent.size.width, y + parent.size.height)
    })
    return bounds
}

