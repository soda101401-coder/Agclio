package ai.antigem.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private data class SpinnerPose(val start: Double, val sweep: Double)

private object BreathingArcGeometry {
    const val BOX_SIZE = 16f
    const val CENTER = 8.0
    const val RADIUS = 5.8
    const val STROKE_WIDTH = 1.45f
    const val ROTATION_MS = 1_000L
    const val BREATHE_MS = 1_600L
    const val MIN_SWEEP = 0.28
    const val MAX_SWEEP = 0.72
    private const val MID_OFFSET = 0.12
    private const val TAU = 2 * PI
    private val BreatheEasing = CubicBezierEasing(0.45f, 0f, 0.3f, 1f)

    val StillPose = SpinnerPose(start = -PI / 2, sweep = TAU * 0.6)

    fun pose(clockMs: Long): SpinnerPose {
        val rotation = clockMs.mod(ROTATION_MS).toDouble() / ROTATION_MS * TAU
        val phase = clockMs.mod(BREATHE_MS).toDouble() / BREATHE_MS
        val dash: Double
        val offset: Double
        if (phase < 0.5) {
            val eased = BreatheEasing.transform((phase / 0.5).toFloat()).toDouble()
            dash = MIN_SWEEP + (MAX_SWEEP - MIN_SWEEP) * eased
            offset = MID_OFFSET * eased
        } else {
            val eased = BreatheEasing.transform(((phase - 0.5) / 0.5).toFloat()).toDouble()
            dash = MAX_SWEEP + (MIN_SWEEP - MAX_SWEEP) * eased
            offset = MID_OFFSET + (1.0 - MID_OFFSET) * eased
        }
        return SpinnerPose(start = rotation + offset * TAU, sweep = dash * TAU)
    }

    fun arcPoints(pose: SpinnerPose, segments: Int = 40): List<Offset> =
        (0..segments).map { i ->
            val angle = pose.start + pose.sweep * i / segments
            Offset((CENTER + RADIUS * cos(angle)).toFloat(), (CENTER + RADIUS * sin(angle)).toFloat())
        }
}

private class ArcToCheckMorph(pose: SpinnerPose) {
    private val targets: List<Offset> = sampledCheck()
    private val angles: List<Double>

    init {
        val forward = sampleAngles(pose, reversed = false)
        val backward = sampleAngles(pose, reversed = true)
        angles = if (travel(forward, targets) <= travel(backward, targets)) forward else backward
    }

    fun points(ms: Double): List<Offset> {
        val t = (ms / DURATION_MS).coerceIn(0.0, 1.0)
        val spin = EXTRA_ROTATION * (1.0 - (1.0 - t).pow(3))
        return targets.indices.map { i ->
            val frac = i.toDouble() / POINT_COUNT
            val bend = easeBend(((t - frac * STAGGER) / (1.0 - STAGGER)).coerceIn(0.0, 1.0))
            val angle = angles[i] + spin
            val ax = BreathingArcGeometry.CENTER + BreathingArcGeometry.RADIUS * cos(angle)
            val ay = BreathingArcGeometry.CENTER + BreathingArcGeometry.RADIUS * sin(angle)
            Offset(
                (ax + (targets[i].x - ax) * bend).toFloat(),
                (ay + (targets[i].y - ay) * bend).toFloat()
            )
        }
    }

    companion object {
        const val DURATION_MS = 520.0
        const val POINT_COUNT = 32
        const val END_STROKE_WIDTH = 1.35f
        const val POP_LEAD_MS = 110.0
        const val POP_DURATION_MS = 230.0
        const val POP_SCALE = 1.09f
        const val TOTAL_MS = DURATION_MS - POP_LEAD_MS + POP_DURATION_MS

        private const val EXTRA_ROTATION = 1.2
        private const val STAGGER = 0.22
        private const val COST_ROTATION = 0.6
        private const val POP_PEAK = 0.45
        private val PopEasing = CubicBezierEasing(0f, 0f, 0.58f, 1f)
        private val CheckLine = listOf(Offset(2.8f, 8.2f), Offset(6.2f, 11.4f), Offset(13.2f, 4.4f))

        fun sampledCheck(): List<Offset> {
            val (a, b, c) = CheckLine
            val s1 = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble())
            val s2 = hypot((c.x - b.x).toDouble(), (c.y - b.y).toDouble())
            val cornerIdx = (POINT_COUNT * s1 / (s1 + s2)).roundToInt()
            return (0..POINT_COUNT).map { i ->
                if (i <= cornerIdx) {
                    val p = i.toFloat() / cornerIdx
                    Offset(a.x + (b.x - a.x) * p, a.y + (b.y - a.y) * p)
                } else {
                    val p = (i - cornerIdx).toFloat() / (POINT_COUNT - cornerIdx)
                    Offset(b.x + (c.x - b.x) * p, b.y + (c.y - b.y) * p)
                }
            }
        }

        fun strokeWidth(ms: Double): Float {
            val bend = easeBend((ms / DURATION_MS).coerceIn(0.0, 1.0)).toFloat()
            return BreathingArcGeometry.STROKE_WIDTH + (END_STROKE_WIDTH - BreathingArcGeometry.STROKE_WIDTH) * bend
        }

        fun scale(ms: Double): Float {
            val progress = ((ms - (DURATION_MS - POP_LEAD_MS)) / POP_DURATION_MS).coerceIn(0.0, 1.0)
            if (progress <= 0.0 || progress >= 1.0) return 1f
            val eased = PopEasing.transform(progress.toFloat()).toDouble()
            return if (eased < POP_PEAK) {
                (1.0 + (POP_SCALE - 1.0) * eased / POP_PEAK).toFloat()
            } else {
                (POP_SCALE - (POP_SCALE - 1.0) * (eased - POP_PEAK) / (1.0 - POP_PEAK)).toFloat()
            }
        }

        private fun sampleAngles(pose: SpinnerPose, reversed: Boolean): List<Double> =
            (0..POINT_COUNT).map { i ->
                val f = i.toDouble() / POINT_COUNT
                pose.start + pose.sweep * (if (reversed) 1.0 - f else f)
            }

        private fun travel(angles: List<Double>, targets: List<Offset>): Double =
            angles.indices.sumOf { i ->
                val a = angles[i] + COST_ROTATION
                val x = BreathingArcGeometry.CENTER + BreathingArcGeometry.RADIUS * cos(a)
                val y = BreathingArcGeometry.CENTER + BreathingArcGeometry.RADIUS * sin(a)
                hypot(x - targets[i].x, y - targets[i].y)
            }

        private fun easeBend(t: Double): Double =
            if (t < 0.5) 4 * t * t * t else 1.0 - abs(-2 * t + 2).pow(3) / 2.0
    }
}

private fun DrawScope.drawNormalizedPolyline(points: List<Offset>, color: Color, strokeWidth: Float) {
    if (points.size < 2) return
    val unit = size.minDimension / BreathingArcGeometry.BOX_SIZE
    val path = Path().apply {
        moveTo(points[0].x * unit, points[0].y * unit)
        for (i in 1 until points.size) {
            lineTo(points[i].x * unit, points[i].y * unit)
        }
    }
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = strokeWidth * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}

@Composable
private fun PulsingStatusDot(color: Color, animated: Boolean) {
    if (!animated) {
        Box(modifier = Modifier.size(6.dp).background(color, CircleShape))
        return
    }
    val alpha by rememberInfiniteTransition(label = "attention_dot").animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse
        ),
        label = "attention_dot_alpha"
    )
    Box(
        modifier = Modifier
            .size(6.dp)
            .alpha(alpha)
            .background(color, CircleShape)
    )
}

private fun formatElapsedTimer(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs / 1000L).coerceAtLeast(0L)
    if (totalSeconds < 60L) return "${totalSeconds}s"
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
}

/**
 * Rich, phase-aware floating status pill backed by [AgentRunSnapshot].
 * Renders:
 * - Phase-aware indicator (breathing arc spinner while active, amber pulsing dot for attention/approval/rate-limit,
 *   checkmark morph on completion, static dot for failed/interrupted/canceled).
 * - Live elapsed timer ticked every 1s only while `snapshot.isActive && snapshot.startedAtMs != null`.
 * - Primary label, optional target object (ellipsized), step/subagent/retry badge, and compact semantic operation summary.
 */
@Composable
fun TurnStatusPill(
    snapshot: AgentRunSnapshot,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    if (snapshot.phase == AgentRunPhase.IDLE) return

    val reducedMotion = LocalReducedMotion.current
    val animationsOn = !reducedMotion
    val isAttention = snapshot.phase.needsAttention
    val isDone = snapshot.phase == AgentRunPhase.COMPLETED
    val isFailed = snapshot.phase == AgentRunPhase.FAILED
    val isTerminalOther = snapshot.phase == AgentRunPhase.INTERRUPTED || snapshot.phase == AgentRunPhase.CANCELED
    val isWorking = snapshot.isActive && !isAttention

    var nowMs by remember(snapshot.conversationId, snapshot.startedAtMs) {
        mutableLongStateOf(System.currentTimeMillis())
    }
    LaunchedEffect(snapshot.isActive, snapshot.startedAtMs) {
        val start = snapshot.startedAtMs
        if (snapshot.isActive && start != null) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val elapsedText = remember(snapshot.startedAtMs, snapshot.updatedAtMs, snapshot.isActive, nowMs) {
        val start = snapshot.startedAtMs ?: return@remember null
        val refEnd = if (snapshot.isActive) nowMs else snapshot.updatedAtMs.takeIf { it >= start } ?: nowMs
        formatElapsedTimer(refEnd - start)
    }

    val borderColor by animateColorAsState(
        targetValue = when {
            isFailed -> AppColors.danger.copy(alpha = 0.55f)
            isAttention -> AppColors.warning.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
        },
        animationSpec = AppMotion.standardTween(reducedMotion = reducedMotion),
        label = "snapshot_pill_border"
    )
    val textColor by animateColorAsState(
        targetValue = when {
            isFailed -> AppColors.danger
            isAttention -> AppColors.warning
            isDone -> MaterialTheme.colorScheme.onSurface
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = AppMotion.standardTween(reducedMotion = reducedMotion),
        label = "snapshot_pill_text"
    )

    val clockMs = remember { mutableLongStateOf(System.currentTimeMillis()) }
    var activeMorph by remember { mutableStateOf<ArcToCheckMorph?>(null) }
    val morphElapsed = remember { Animatable(0f) }

    LaunchedEffect(snapshot.phase, animationsOn) {
        if (isWorking && animationsOn) {
            activeMorph = null
            morphElapsed.snapTo(0f)
            while (true) {
                withFrameMillis { clockMs.longValue = System.currentTimeMillis() }
            }
        } else if (isDone && animationsOn) {
            val pose = BreathingArcGeometry.pose(clockMs.longValue)
            activeMorph = ArcToCheckMorph(pose)
            morphElapsed.snapTo(0f)
            morphElapsed.animateTo(
                targetValue = ArcToCheckMorph.TOTAL_MS.toFloat(),
                animationSpec = tween(
                    durationMillis = ArcToCheckMorph.TOTAL_MS.roundToInt(),
                    easing = androidx.compose.animation.core.LinearEasing
                )
            )
        }
    }

    val spinnerColor = MaterialTheme.colorScheme.onSurfaceVariant
    val checkColor = AppColors.success
    val mutedText = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
    val opsSummary = remember(snapshot.operationCounts) { snapshot.compactOperationsText() }
    val badgeText = remember(snapshot.completedSteps, snapshot.totalSteps, snapshot.activeSubagentCount, snapshot.retryAttempt, snapshot.maxRetries) {
        buildList {
            when {
                snapshot.totalSteps != null && snapshot.totalSteps!! > 0 ->
                    add("${snapshot.completedSteps}/${snapshot.totalSteps}")
                snapshot.completedSteps > 0 ->
                    add("${snapshot.completedSteps}步")
            }
            if (snapshot.activeSubagentCount > 0) {
                add("子任务 ${snapshot.activeSubagentCount}")
            }
            if (snapshot.retryAttempt > 0) {
                val maxPart = if (snapshot.maxRetries > 0) "/${snapshot.maxRetries}" else ""
                add("重试 ${snapshot.retryAttempt}$maxPart")
            }
        }.joinToString(" · ")
    }

    val pillModifier = modifier.animateContentSize(
        animationSpec = AppMotion.standardTween(reducedMotion = reducedMotion)
    )
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            when {
                isAttention -> PulsingStatusDot(color = AppColors.warning, animated = animationsOn)
                isFailed -> Box(modifier = Modifier.size(6.dp).background(AppColors.danger, CircleShape))
                isTerminalOther -> Box(modifier = Modifier.size(6.dp).background(mutedText, CircleShape))
                else -> {
                    val morphMs = morphElapsed.value.toDouble()
                    val popScale = if (isDone && animationsOn) ArcToCheckMorph.scale(morphMs) else 1f
                    Canvas(
                        modifier = Modifier
                            .size(15.dp)
                            .graphicsLayer {
                                scaleX = popScale
                                scaleY = popScale
                            }
                    ) {
                        if (isDone) {
                            val morph = activeMorph
                            if (morph != null && animationsOn) {
                                val c = lerp(
                                    spinnerColor,
                                    checkColor,
                                    (morphMs / ArcToCheckMorph.DURATION_MS).coerceIn(0.0, 1.0).toFloat()
                                )
                                drawNormalizedPolyline(
                                    points = morph.points(morphMs),
                                    color = c,
                                    strokeWidth = ArcToCheckMorph.strokeWidth(morphMs)
                                )
                            } else {
                                drawNormalizedPolyline(
                                    points = ArcToCheckMorph.sampledCheck(),
                                    color = checkColor,
                                    strokeWidth = ArcToCheckMorph.END_STROKE_WIDTH
                                )
                            }
                        } else {
                            val pose = if (animationsOn) {
                                BreathingArcGeometry.pose(clockMs.longValue)
                            } else {
                                BreathingArcGeometry.StillPose
                            }
                            drawNormalizedPolyline(
                                points = BreathingArcGeometry.arcPoints(pose),
                                color = spinnerColor,
                                strokeWidth = BreathingArcGeometry.STROKE_WIDTH
                            )
                        }
                    }
                }
            }

            AnimatedContent(
                targetState = snapshot.effectiveLabel,
                transitionSpec = {
                    if (reducedMotion) {
                        androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                    } else {
                        (slideInVertically(AppMotion.standardTween()) { it / 2 } + fadeIn(AppMotion.standardTween())) togetherWith
                            (slideOutVertically(AppMotion.standardTween(AppMotion.Durations.FAST)) { -it / 2 } +
                                fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST)))
                    }
                },
                label = "snapshot_pill_label"
            ) { text ->
                Text(
                    text = text,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            snapshot.targetObject?.takeIf { it.isNotBlank() }?.let { target ->
                Text(
                    text = target,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }

            if (badgeText.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                ) {
                    Text(
                        text = badgeText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }

            if (opsSummary.isNotBlank()) {
                Text(
                    text = opsSummary,
                    fontSize = 11.sp,
                    color = mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (elapsedText != null) {
                Text(
                    text = elapsedText,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = mutedText,
                    maxLines = 1
                )
            }
        }
    }

    val isDark = isAppInDarkTheme()
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = pillModifier,
            shape = RoundedCornerShape(AntiGemDesign.radii.pill),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, borderColor),
            shadowElevation = if (isDark) 0.dp else 2.dp,
            content = content
        )
    } else {
        Surface(
            modifier = pillModifier,
            shape = RoundedCornerShape(AntiGemDesign.radii.pill),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, borderColor),
            shadowElevation = if (isDark) 0.dp else 2.dp,
            content = content
        )
    }
}
