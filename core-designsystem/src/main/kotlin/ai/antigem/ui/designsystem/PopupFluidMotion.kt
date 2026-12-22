package ai.antigem.ui.designsystem

import ai.antigem.theme.Ios27Motion
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** iOS-style two-body choreography. Attribution and license: third_party/NOTICES.md. */
internal data class PopupFluidPose(
    val platter: Rect,
    val platterRadius: Float,
    val drop: Rect,
    val blend: Float,
    val bodyAlpha: Float,
    val sourceAlpha: Float,
    val bodyBlurDp: Float,
) {
    fun interpolate(to: PopupFluidPose, phase: Float) = PopupFluidPose(
        mixRect(platter, to.platter, phase),
        mix(platterRadius, to.platterRadius, phase),
        mixRect(drop, to.drop, phase),
        mix(blend, to.blend, phase),
        mix(bodyAlpha, to.bodyAlpha, phase),
        mix(sourceAlpha, to.sourceAlpha, phase),
        mix(bodyBlurDp, to.bodyBlurDp, phase),
    )
}

internal const val POPUP_FLUID_OPEN_MS = 450
internal const val POPUP_FLUID_CLOSE_MS = 500
private const val DROP_SHARE = 0.25f
private const val PANE_IN_CONTROL = 0.41f

internal fun popupFluidClosed(anchor: Rect): PopupFluidPose {
    val side = min(anchor.width, anchor.height) * PANE_IN_CONTROL
    return PopupFluidPose(box(anchor.center, side, side), side / 2f, anchor, 0f, 0f, 1f, 0f)
}

internal fun popupFluidOpen(
    anchor: Rect,
    card: Rect,
    radius: Float,
    density: Float,
    seconds: Float,
    interrupted: PopupFluidPose? = null,
): PopupFluidPose {
    val blend = 28f * density
    val shortest = min(anchor.width, anchor.height)
    val ext = max(anchor.width, anchor.height)
    val inset = ext * DROP_SHARE / 2f + blend + 8f * density
    val sunk = mixOffset(anchor.center, card.center, DROP_SHARE)
    val target = if (card.width <= inset * 2 || card.height <= inset * 2) card.center else Offset(
        sunk.x.coerceIn(card.left + inset, card.right - inset),
        sunk.y.coerceIn(card.top + inset, card.bottom - inset),
    )
    val tucked = box(target, anchor.width * DROP_SHARE, anchor.height * DROP_SHARE)
    if (seconds >= POPUP_FLUID_OPEN_MS / 1000f) {
        return PopupFluidPose(card, radius, tucked, 0f, 1f, 0f, 0f)
    }
    if (seconds <= 0f) return interrupted ?: popupFluidClosed(anchor)

    val progress = springProgress(seconds, Ios27Motion.PopupOpenStiffness, Ios27Motion.PopupOpenDampingRatio)
    val t = progress.coerceIn(0f, 1f)
    val k = mix(PANE_IN_CONTROL * shortest / card.width.coerceAtLeast(1f), 1f, progress)
    val height = mix(card.width, card.height, progress)
    val direction = card.center.y - anchor.center.y
    val dip = sign(direction) * (min(1f, abs(direction) / (30f * density)) * 23f * density + .124f * abs(direction)) *
        Ios27Motion.riseAndFall(seconds, .098f, 3.3f)
    val tail = (1f - progress).coerceIn(0f, 1f)
    val platter = box(
        mixOffset(anchor.center, card.center, progress) + Offset(0f, dip),
        card.width * k + (anchor.width - shortest) * tail,
        height * k + (anchor.height - shortest) * tail,
    )
    val round = (min(height * .5f, radius + card.width * .48f *
        (1f - springProgress((seconds - .07f).coerceAtLeast(0f), 324f, .75f))) * k).coerceAtLeast(0f)
    val drop = mixRect(anchor, tucked, t)
    val blur = (4f * (1f - t) + (1.9f * Ios27Motion.riseAndFall(seconds, .069f, 2.1f)).pow(2)).coerceAtMost(8f)
    val working = PopupFluidPose(platter, round, drop, blend * (1f - smooth(.78f, 1f, t)),
        t, (1f - t / .25f).coerceIn(0f, 1f), blur)
    // A rapid reopen starts at the actual in-flight pose, not at the source button again.
    return interrupted?.interpolate(working, smooth(0f, .11f, seconds)) ?: working
}

internal fun popupFluidReturn(
    anchor: Rect,
    from: PopupFluidPose,
    density: Float,
    seconds: Float,
): PopupFluidPose {
    if (seconds <= 0f) return from
    val duration = POPUP_FLUID_CLOSE_MS / 1000f
    if (seconds >= duration) return popupFluidClosed(anchor)
    val ringing = 1f - smooth(.4f, duration, seconds)
    val progress = 1f + (springProgress(seconds, Ios27Motion.PopupDropletReturnStiffness,
        Ios27Motion.PopupDropletReturnDampingRatio) - 1f) * ringing
    val direction = from.platter.center.y - anchor.center.y
    val dip = min(.21f * abs(direction), 22f * density) * sign(direction) *
        Ios27Motion.riseAndFall(seconds, .072f, 2.4f) * ringing
    val lift = min(.25f * abs(direction), 19f * density) * sign(direction) *
        Ios27Motion.riseAndFall(seconds, .176f, 4.9f) * ringing
    val shortest = min(anchor.width, anchor.height)
    val k = mix(1f, PANE_IN_CONTROL * shortest / max(from.platter.width, from.platter.height).coerceAtLeast(1f), progress)
    val t = progress.coerceIn(0f, 1f)
    val platter = box(
        mixOffset(from.platter.center, anchor.center, progress) + Offset(0f, dip),
        from.platter.width * k + (anchor.width - shortest) * t,
        mix(from.platter.height, from.platter.width, progress) * k + (anchor.height - shortest) * t,
    )
    val drop = box(
        mixOffset(from.drop.center, anchor.center, progress) - Offset(0f, lift),
        mix(from.drop.width, anchor.width, t),
        mix(from.drop.height, anchor.height, t),
    )
    val absorption = smooth(.6f, .9f, seconds / duration)
    val initial = smooth(0f, .05f, seconds)
    val reveal = from.bodyAlpha * (1f - smooth(0f, .1f, seconds))
    val round = (mix(from.platterRadius, from.platter.width / 2f, progress) * k).coerceAtLeast(0f)
    return PopupFluidPose(platter, round, drop, mix(from.blend, 28f * density, initial) * (1f - absorption),
        reveal, mix(from.sourceAlpha, 1f, smooth(0f, .47f, seconds)), mix(from.bodyBlurDp, 8f, 1f - reveal))
}

// Same distance field as the AGSL renderer, allowing geometry to be checked without a GPU.
internal fun popupFluidDistance(pose: PopupFluidPose, point: Offset): Float {
    val a = rectDistance(pose.platter, pose.platterRadius, point)
    val b = rectDistance(pose.drop, min(pose.drop.width, pose.drop.height) / 2f, point)
    if (pose.blend <= 0f) return min(a, b)
    val h = (.5f + .5f * (b - a) / pose.blend).coerceIn(0f, 1f)
    return mix(b, a, h) - pose.blend * h * (1f - h)
}

private fun rectDistance(rect: Rect, r: Float, p: Offset): Float {
    val round = min(r, min(rect.width, rect.height) / 2f)
    val dx = abs(p.x - rect.center.x) - rect.width / 2f + round
    val dy = abs(p.y - rect.center.y) - rect.height / 2f + round
    return hypot(max(dx, 0f), max(dy, 0f)) + min(max(dx, dy), 0f) - round
}

private fun box(c: Offset, w: Float, h: Float): Rect {
    val dx = (w * .5f).coerceAtLeast(.005f)
    val dy = (h * .5f).coerceAtLeast(.005f)
    return Rect(c.x - dx, c.y - dy, c.x + dx, c.y + dy)
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun mixOffset(a: Offset, b: Offset, t: Float) = Offset(mix(a.x, b.x, t), mix(a.y, b.y, t))
private fun mixRect(a: Rect, b: Rect, t: Float) = Rect(
    mix(a.left, b.left, t), mix(a.top, b.top, t), mix(a.right, b.right, t), mix(a.bottom, b.bottom, t),
)
private fun sign(x: Float) = if (x > 0f) 1f else if (x < 0f) -1f else 0f

private fun smooth(start: Float, end: Float, v: Float): Float {
    val f = ((v - start) / (end - start)).coerceIn(0f, 1f)
    return f * f * (3f - 2f * f)
}

private fun springProgress(seconds: Float, stiffness: Float, damping: Float): Float {
    val omega = sqrt(stiffness)
    val w = omega * sqrt(1f - damping * damping)
    val t = w * seconds
    return 1f - exp(-damping * omega * seconds) * (cos(t) + damping * omega / w * sin(t))
}
