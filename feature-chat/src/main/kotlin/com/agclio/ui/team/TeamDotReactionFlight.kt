package com.agclio.ui.team

import android.graphics.Paint
import android.graphics.Typeface
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.chat.gestureScreenBounds
import com.agclio.ui.designsystem.DsMaterialPreset
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import com.agclio.ui.designsystem.dsSoftPopoverShadow
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

private val REACTION_PARTICLE_PALETTES: Map<String, List<Color>> = mapOf(
    "\uD83C\uDF83" to listOf(Color(0xFFFF7A00), Color(0xFFFFB300), Color(0xFFFF3D00), Color(0xFFFFD54F)),
    "\u2764\uFE0F" to listOf(Color(0xFFFF2D55), Color(0xFFFF6B8B), Color(0xFFFF94A8), Color(0xFFFFFFFF)),
    "\uD83D\uDD25" to listOf(Color(0xFFFF5722), Color(0xFFFF9800), Color(0xFFFFEB3B), Color(0xFFFF3D00)),
    "\uD83D\uDC4D" to listOf(Color(0xFFFFB300), Color(0xFF0A84FF), Color(0xFF64B5FF), Color(0xFFFFE082)),
    "\uD83D\uDC4F" to listOf(Color(0xFFFFB300), Color(0xFFFFD54F), Color(0xFFFF8F00), Color(0xFFFFF8E1)),
    "\uD83D\uDCAF" to listOf(Color(0xFFFF2D55), Color(0xFFFF5252), Color(0xFFFFD740), Color(0xFFFFFFFF)),
    "\u26A1" to listOf(Color(0xFFFFD600), Color(0xFFFFF176), Color(0xFF40C4FF), Color(0xFFFFFFFF)),
    "\uD83C\uDF89" to listOf(Color(0xFFFF4081), Color(0xFF00E5FF), Color(0xFFFFD740), Color(0xFF69F0AE)),
    "\u2764\uFE0F\u200D\uD83D\uDD25" to listOf(Color(0xFFFF3D00), Color(0xFFFF9100), Color(0xFFFFD740), Color(0xFFFF4081)),
    "\uD83E\uDD2F" to listOf(Color(0xFFFF6D00), Color(0xFFFFD600), Color(0xFFEA80FC), Color(0xFF40C4FF)),
    "\uD83E\uDD84" to listOf(Color(0xFFFF80AB), Color(0xFFB388FF), Color(0xFF80D8FF), Color(0xFFFFF59D)),
    "\u2728" to listOf(Color(0xFFFFD740), Color(0xFFFFF59D), Color(0xFFFFFFFF), Color(0xFF80D8FF)),
    "\uD83E\uDEE1" to listOf(Color(0xFF69F0AE), Color(0xFF40C4FF), Color(0xFFFFD740), Color(0xFFFFFFFF)),
)

private val FULL_CHARGE_COMPANION_EMOJIS: Map<String, String> = mapOf(
    "\u2764\uFE0F" to "\uD83D\uDC96",
    "\uD83E\uDD70" to "\uD83D\uDC96",
    "\uD83D\uDD25" to "\uD83D\uDCA5",
    "\u2764\uFE0F\u200D\uD83D\uDD25" to "\uD83D\uDCA5",
    "\uD83C\uDF89" to "\uD83C\uDF8A",
    "\uD83E\uDD2F" to "\uD83D\uDCAB",
    "\u26A1" to "\uD83D\uDCA5",
)

private val DEFAULT_PARTICLE_PALETTE = listOf(
    Color(0xFFFFB300),
    Color(0xFF0A84FF),
    Color(0xFFFF5E7E),
    Color(0xFFFFFFFF),
)

@Immutable
internal data class TeamDotReactionImpact(
    val seq: Int,
    val isNew: Boolean,
)

internal class TeamDotReactionFlyer(
    val messageId: String,
    val emoji: String,
    val start: Offset,
    val control: Offset,
    val end: Offset,
    val startSizePx: Float,
    val peakSizePx: Float,
    val endSizePx: Float,
    val durationSec: Float,
    val chargeLevel: Float,
    val onLanded: () -> Unit,
    var elapsedSec: Float = 0f,
    var finished: Boolean = false,
)

internal class TeamDotReactionParticle(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    val gravity: Float,
    val drag: Float,
    val sizePx: Float,
    val color: Color,
    val emoji: String?,
    val durationSec: Float,
    var elapsedSec: Float = 0f,
)

/**
 * Coordinates parabolic emoji flights, particle bursts, and target corner badge landing pulses
 * across the Team Dot timeline and message context overlay.
 */
@Stable
internal class TeamDotReactionFlightCoordinator {
    private val anchors = HashMap<String, Offset>()
    internal val flyers = mutableStateListOf<TeamDotReactionFlyer>()
    internal val particles = mutableStateListOf<TeamDotReactionParticle>()
    internal val impacts = mutableStateMapOf<String, TeamDotReactionImpact>()
    private var impactSeq = 0
    internal var overlayWindowOrigin by mutableStateOf(Offset.Zero)
    internal var activeTick by mutableIntStateOf(0)

    val hasActiveEffects: Boolean
        get() = flyers.isNotEmpty() || particles.isNotEmpty()

    fun registerAnchor(messageId: String, windowCenter: Offset) {
        anchors[messageId] = windowCenter
    }

    fun unregisterAnchor(messageId: String) {
        anchors.remove(messageId)
    }

    fun impactFor(messageId: String): TeamDotReactionImpact? = impacts[messageId]

    fun triggerImpact(messageId: String, isNew: Boolean) {
        impactSeq += 1
        impacts[messageId] = TeamDotReactionImpact(seq = impactSeq, isNew = isNew)
    }

    fun launchFlight(
        messageId: String,
        emoji: String,
        startWindowOffset: Offset,
        fallbackEndWindowOffset: Offset,
        chargeLevel: Float,
        density: Float,
        reducedMotion: Boolean,
        isNewBadge: Boolean,
    ) {
        val targetWindow = anchors[messageId] ?: fallbackEndWindowOffset
        if (reducedMotion) {
            triggerImpact(messageId, isNew = isNewBadge)
            return
        }
        val clampedCharge = chargeLevel.coerceIn(0f, 1f)
        val start = startWindowOffset - overlayWindowOrigin
        val end = targetWindow - overlayWindowOrigin
        val midX = (start.x + end.x) * 0.5f + (if (end.x >= start.x) -18f else 18f) * density
        val arcLift = (64f + clampedCharge * 38f) * density
        val midY = min(start.y, end.y) - arcLift

        spawnBurst(
            origin = start,
            emoji = emoji,
            count = (6 + (clampedCharge * 8).roundToInt()),
            speedScale = 0.72f + clampedCharge * 0.45f,
            includeMiniEmojis = clampedCharge > 0.25f,
            density = density,
        )

        val flyer = TeamDotReactionFlyer(
            messageId = messageId,
            emoji = emoji,
            start = start,
            control = Offset(midX, midY),
            end = end,
            startSizePx = (24f + clampedCharge * 28f) * density,
            peakSizePx = (34f + clampedCharge * 26f) * density,
            endSizePx = 15f * density,
            durationSec = 0.42f + clampedCharge * 0.10f,
            chargeLevel = clampedCharge,
            onLanded = {
                    triggerImpact(messageId, isNew = isNewBadge)
                spawnBurst(
                    origin = end,
                    emoji = emoji,
                    count = 12 + (clampedCharge * 12).roundToInt(),
                    speedScale = 1.0f + clampedCharge * 0.55f,
                    includeMiniEmojis = true,
                    density = density,
                )
                if (clampedCharge >= 0.92f) {
                    spawnBurst(
                        origin = end,
                        emoji = FULL_CHARGE_COMPANION_EMOJIS[emoji] ?: "\u2728",
                        count = 10,
                        speedScale = 1.42f,
                        includeMiniEmojis = true,
                        density = density,
                    )
                }
            },
        )
        flyers.add(flyer)
        activeTick += 1
    }

    private fun spawnBurst(
        origin: Offset,
        emoji: String,
        count: Int,
        speedScale: Float,
        includeMiniEmojis: Boolean,
        density: Float,
    ) {
        val palette = REACTION_PARTICLE_PALETTES[emoji] ?: DEFAULT_PARTICLE_PALETTE
        for (i in 0 until count) {
            val angle = (2.0 * PI * i / count) + (Random.nextDouble() - 0.5) * 0.45
            val speed = (85f + Random.nextFloat() * 145f) * speedScale * density
            val isMiniEmoji = includeMiniEmojis && i % 4 == 0
            particles.add(
                TeamDotReactionParticle(
                    x = origin.x,
                    y = origin.y,
                    vx = (cos(angle) * speed).toFloat(),
                    vy = (sin(angle) * speed).toFloat() - 36f * density,
                    gravity = (260f + Random.nextFloat() * 110f) * density,
                    drag = 0.94f,
                    sizePx = (if (isMiniEmoji) 10f + Random.nextFloat() * 4f else 2.6f + Random.nextFloat() * 2.8f) * density,
                    color = palette[i % palette.size],
                    emoji = if (isMiniEmoji) emoji else null,
                    durationSec = 0.42f + Random.nextFloat() * 0.24f,
                ),
            )
        }
    }

    internal fun step(dtSec: Float) {
        val clampedDt = dtSec.coerceIn(0.001f, 0.05f)
        var i = flyers.lastIndex
        while (i >= 0) {
            val f = flyers[i]
            f.elapsedSec += clampedDt
            if (f.elapsedSec >= f.durationSec && !f.finished) {
                f.finished = true
                flyers.removeAt(i)
                f.onLanded()
            }
            i--
        }

        var j = particles.lastIndex
        while (j >= 0) {
            val p = particles[j]
            p.elapsedSec += clampedDt
            if (p.elapsedSec >= p.durationSec) {
                particles.removeAt(j)
            } else {
                p.vx *= p.drag
                p.vy = p.vy * p.drag + p.gravity * clampedDt
                p.x += p.vx * clampedDt
                p.y += p.vy * clampedDt
            }
            j--
        }
        activeTick += 1
    }
}

/**
 * Full-screen non-blocking canvas that renders flying reactions and impact particles
 * smoothly above the chat stream even after the context overlay closes.
 */
@Composable
internal fun TeamDotReactionFlightOverlay(
    coordinator: TeamDotReactionFlightCoordinator,
    modifier: Modifier = Modifier,
) {
    val active = coordinator.hasActiveEffects
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        var lastNanos = 0L
        while (coordinator.hasActiveEffects) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val dt = (frameNanos - lastNanos) / 1_000_000_000f
                    coordinator.step(dt)
                }
                lastNanos = frameNanos
            }
        }
    }

    val emojiPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                val bounds = coords.gestureScreenBounds() ?: return@onGloballyPositioned
                coordinator.overlayWindowOrigin = Offset(bounds.left, bounds.top)
            },
    ) {
        if (coordinator.hasActiveEffects) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Read inside draw, not composition: particles do not invalidate
                // the surrounding chat layout on each animation frame.
                if (coordinator.activeTick < 0) return@Canvas

                coordinator.particles.forEach { p ->
                    val progress = (p.elapsedSec / p.durationSec).coerceIn(0f, 1f)
                    val alpha = (1f - progress * progress).coerceIn(0f, 1f)
                    if (p.emoji != null) {
                        val scale = 0.72f + (1f - progress) * 0.48f
                        emojiPaint.textSize = p.sizePx * scale
                        emojiPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
                        val baselineY = p.y - (emojiPaint.ascent() + emojiPaint.descent()) * 0.5f
                        drawContext.canvas.nativeCanvas.drawText(p.emoji, p.x, baselineY, emojiPaint)
                    } else {
                        drawCircle(
                            color = p.color.copy(alpha = alpha),
                            radius = p.sizePx * (1f - progress * 0.45f),
                            center = Offset(p.x, p.y),
                        )
                    }
                }

                coordinator.flyers.forEach { f ->
                    val rawT = (f.elapsedSec / f.durationSec).coerceIn(0f, 1f)
                    val t = easeOutCubic(rawT)
                    val inv = 1f - t
                    val x = inv * inv * f.start.x + 2f * inv * t * f.control.x + t * t * f.end.x
                    val y = inv * inv * f.start.y + 2f * inv * t * f.control.y + t * t * f.end.y
                    val sizePx = if (t < 0.36f) {
                        val k = t / 0.36f
                        f.startSizePx + (f.peakSizePx - f.startSizePx) * k
                    } else {
                        val k = (t - 0.36f) / 0.64f
                        f.peakSizePx + (f.endSizePx - f.peakSizePx) * k
                    }
                    emojiPaint.textSize = sizePx
                    emojiPaint.alpha = 255
                    val baselineY = y - (emojiPaint.ascent() + emojiPaint.descent()) * 0.5f
                    drawContext.canvas.nativeCanvas.drawText(f.emoji, x, baselineY, emojiPaint)
                }
            }
        }
    }
}

private fun easeOutCubic(t: Float): Float {
    val inv = 1f - t.coerceIn(0f, 1f)
    return 1f - inv * inv * inv
}
