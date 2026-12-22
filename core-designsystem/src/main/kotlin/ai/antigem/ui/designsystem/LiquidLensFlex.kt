package ai.antigem.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Kotlin/Compose adaptation of TelegramMessenger/Telegram-iOS `LiquidLensFlex.swift`
 * (4334a025cfdf, GPL-2.0-or-later; see docs/ui/motion.md), (reverse-engineered from UIKitCore 27.0
 * `_UIFlexInteraction` loupe variant 4).
 *
 * Provides frame-rate-independent EMA velocity/acceleration tracking, size-interpolated flex bounds
 * (`37dp..70dp`), smooth `tanh` asymptotic `softClamp`, and a 480 Hz semi-implicit Euler spring
 * integrator for velocity-coupled stretch/squash and leading-edge drift anchoring.
 */
@Stable
data class LiquidLensFlexSpec(
    val movementScalePoints: Float,
    val movementMinScale: Float,
    val movementMaxScale: Float,
    val movementNormalizationFactor: Float,
    val response: Float,
    val dampingRatio: Float,
    val trackingResponse: Float,
    val trackingDampingRatio: Float,
) {
    fun scaleRange(dimensionDp: Float): Pair<Float, Float> {
        if (!dimensionDp.isFinite() || dimensionDp <= 0f) return 1f to 1f
        val lower = max(movementMinScale, (dimensionDp - movementScalePoints) / dimensionDp)
        val upper = min((dimensionDp + movementScalePoints) / dimensionDp, movementMaxScale)
        return lower to upper
    }

    companion object {
        // UIKitCore 27.0 sub_1c5126e6c size interpolation endpoints (37pt smallLoupe -> 70pt loupe)
        private const val SmallDimensionDp = 37f
        private const val LargeDimensionDp = 70f

        val SmallLoupe = LiquidLensFlexSpec(
            movementScalePoints = 10f,
            movementMinScale = 0.9f,
            movementMaxScale = 1.1f,
            movementNormalizationFactor = 2000f,
            response = 0.444f,
            dampingRatio = 0.56f,
            trackingResponse = 0.444f,
            trackingDampingRatio = 0.56f,
        )

        val Loupe = LiquidLensFlexSpec(
            movementScalePoints = 100f,
            movementMinScale = 0.75f,
            movementMaxScale = 1.15f,
            movementNormalizationFactor = 2500f,
            response = 0.5f,
            dampingRatio = 1.0f,
            trackingResponse = 0.5f,
            trackingDampingRatio = 0.9f,
        )

        fun forSize(widthDp: Float, heightDp: Float): LiquidLensFlexSpec {
            val minDim = min(widthDp, heightDp)
            val t = if (!minDim.isFinite()) {
                0f
            } else {
                ((minDim - SmallDimensionDp) / (LargeDimensionDp - SmallDimensionDp)).coerceIn(0f, 1f)
            }
            return LiquidLensFlexSpec(
                movementScalePoints = lerp(SmallLoupe.movementScalePoints, Loupe.movementScalePoints, t),
                movementMinScale = lerp(SmallLoupe.movementMinScale, Loupe.movementMinScale, t),
                movementMaxScale = lerp(SmallLoupe.movementMaxScale, Loupe.movementMaxScale, t),
                movementNormalizationFactor = lerp(
                    SmallLoupe.movementNormalizationFactor,
                    Loupe.movementNormalizationFactor,
                    t,
                ),
                response = lerp(SmallLoupe.response, Loupe.response, t),
                dampingRatio = lerp(SmallLoupe.dampingRatio, Loupe.dampingRatio, t),
                trackingResponse = lerp(SmallLoupe.trackingResponse, Loupe.trackingResponse, t),
                trackingDampingRatio = lerp(SmallLoupe.trackingDampingRatio, Loupe.trackingDampingRatio, t),
            )
        }
    }
}

/**
 * Smooth asymptotic soft clamp from `LiquidLensFlex.swift`:
 * `reach = (upper - lower) / 3`, using `limit + reach * tanh(0.55 * (value - limit) / reach)`
 * outside `[lower, upper]` so fast flicks never hit a hard discontinuity wall.
 */
fun liquidLensSoftClamp(value: Float, lower: Float, upper: Float): Float {
    val reach = (upper - lower) / 3f
    if (reach <= 1e-6f) return value.coerceIn(lower, upper)
    return when {
        value < lower -> lower + reach * tanh((0.55f * (value - lower) / reach).toDouble()).toFloat()
        value > upper -> upper + reach * tanh((0.55f * (value - upper) / reach).toDouble()).toFloat()
        else -> value
    }
}

@Stable
data class LiquidLensFlexTarget(
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val driftX: Float = 0f,
    val driftY: Float = 0f,
) {
    companion object {
        val Identity = LiquidLensFlexTarget()

        fun compute(
            velocityX: Float,
            velocityY: Float,
            accelerationX: Float,
            accelerationY: Float,
            widthDp: Float,
            heightDp: Float,
            spec: LiquidLensFlexSpec,
        ): LiquidLensFlexTarget {
            val normFactor = spec.movementNormalizationFactor
            if (normFactor <= 0f || widthDp <= 0f || heightDp <= 0f) return Identity
            val (minX, maxX) = spec.scaleRange(widthDp)
            val (minY, maxY) = spec.scaleRange(heightDp)

            var scaleX = 1f
            var scaleY = 1f
            var driftX = 0f
            var driftY = 0f

            val normX = accelerationX / normFactor
            if (normX.isFinite() && normX != 0f) {
                val stretchX = liquidLensSoftClamp(lerp(1f, maxX, normX), minX, maxX)
                val crossSquashY = liquidLensSoftClamp(lerp(1f, minY, normX), minY, maxY)
                scaleX += stretchX - 1f
                scaleY += crossSquashY - 1f
                driftX += (1f - stretchX) * 0.5f * widthDp * direction(velocityX)
            }

            val normY = accelerationY / normFactor
            if (normY.isFinite() && normY != 0f) {
                val stretchY = liquidLensSoftClamp(lerp(1f, maxY, normY), minY, maxY)
                val crossSquashX = liquidLensSoftClamp(lerp(1f, minX, normY), minX, maxX)
                scaleY += stretchY - 1f
                scaleX += crossSquashX - 1f
                driftY += (1f - stretchY) * 0.5f * heightDp * direction(velocityY)
            }

            return LiquidLensFlexTarget(
                scaleX = scaleX,
                scaleY = scaleY,
                driftX = driftX,
                driftY = driftY,
            )
        }
    }
}

/**
 * Frame-rate-independent EMA velocity and directionless acceleration tracker (`_UIVelocityIntegrator`,
 * EMA factor `0.3` per `1/120 s` tick: `weight = 1 - 0.7^(dt * 120)`).
 */
class LiquidLensMotion {
    private var hasPosition = false
    private var hasVelocity = false
    private var hasAcceleration = false

    var positionX: Float = 0f
        private set
    var positionY: Float = 0f
        private set
    var velocityX: Float = 0f
        private set
    var velocityY: Float = 0f
        private set
    var accelerationX: Float = 0f
        private set
    var accelerationY: Float = 0f
        private set

    fun reset() {
        hasPosition = false
        hasVelocity = false
        hasAcceleration = false
        positionX = 0f
        positionY = 0f
        velocityX = 0f
        velocityY = 0f
        accelerationX = 0f
        accelerationY = 0f
    }

    fun add(sampleX: Float, sampleY: Float, deltaTimeSec: Float) {
        if (!sampleX.isFinite() || !sampleY.isFinite()) return
        if (!hasPosition) {
            positionX = sampleX
            positionY = sampleY
            hasPosition = true
            return
        }
        if (!deltaTimeSec.isFinite() || deltaTimeSec <= 1e-6f) return

        val weight = (1.0 - 0.7.pow(deltaTimeSec.toDouble() * 120.0)).toFloat().coerceIn(0f, 1f)
        val filteredX = lerp(positionX, sampleX, weight)
        val filteredY = lerp(positionY, sampleY, weight)

        val sampleVelX = (filteredX - positionX) / deltaTimeSec
        val sampleVelY = (filteredY - positionY) / deltaTimeSec

        val prevVelX = velocityX
        val prevVelY = velocityY
        velocityX = if (hasVelocity) lerp(prevVelX, sampleVelX, weight) else sampleVelX
        velocityY = if (hasVelocity) lerp(prevVelY, sampleVelY, weight) else sampleVelY

        // Directionless speed-magnitude acceleration: positive while accelerating in either direction.
        val sampleAccX = (abs(velocityX) - abs(prevVelX)) / deltaTimeSec
        val sampleAccY = (abs(velocityY) - abs(prevVelY)) / deltaTimeSec
        accelerationX = if (hasAcceleration) lerp(accelerationX, sampleAccX, weight) else sampleAccX
        accelerationY = if (hasAcceleration) lerp(accelerationY, sampleAccY, weight) else sampleAccY
        hasAcceleration = true

        positionX = filteredX
        positionY = filteredY
        hasVelocity = true
    }
}

/**
 * 480 Hz sub-stepped semi-implicit Euler spring animator for `scaleX`, `scaleY`, `driftX`, `driftY`.
 */
class LiquidLensFlexAnimator {
    var scaleX: Float = 1f
        private set
    var scaleY: Float = 1f
        private set
    var driftX: Float = 0f
        private set
    var driftY: Float = 0f
        private set

    var velocityScaleX: Float = 0f
        private set
    var velocityScaleY: Float = 0f
        private set
    var velocityDriftX: Float = 0f
        private set
    var velocityDriftY: Float = 0f
        private set

    val isSettled: Boolean
        get() = abs(scaleX - 1f) < ScalePositionEpsilon &&
            abs(scaleY - 1f) < ScalePositionEpsilon &&
            abs(driftX) < DriftPositionEpsilon &&
            abs(driftY) < DriftPositionEpsilon &&
            abs(velocityScaleX) < ScaleVelocityEpsilon &&
            abs(velocityScaleY) < ScaleVelocityEpsilon &&
            abs(velocityDriftX) < DriftVelocityEpsilon &&
            abs(velocityDriftY) < DriftVelocityEpsilon

    fun reset() {
        scaleX = 1f
        scaleY = 1f
        driftX = 0f
        driftY = 0f
        velocityScaleX = 0f
        velocityScaleY = 0f
        velocityDriftX = 0f
        velocityDriftY = 0f
    }

    fun step(
        target: LiquidLensFlexTarget,
        spec: LiquidLensFlexSpec,
        isTracking: Boolean,
        deltaTimeSec: Float,
    ) {
        if (!deltaTimeSec.isFinite() || deltaTimeSec <= 0f) return
        val response = (if (isTracking) spec.trackingResponse else spec.response).coerceAtLeast(0.01f)
        val dampingRatio = (if (isTracking) spec.trackingDampingRatio else spec.dampingRatio).coerceAtLeast(0.05f)
        val omega = (2.0 * PI / response.toDouble()).toFloat()
        val stiffness = omega * omega
        val damping = 2f * dampingRatio * omega

        var remaining = deltaTimeSec.coerceIn(0f, MaxFrameDeltaSec)
        while (remaining > 1e-7f) {
            val dt = min(remaining, SubStepSec)
            remaining -= dt

            val fx = -stiffness * (scaleX - target.scaleX) - damping * velocityScaleX
            velocityScaleX += fx * dt
            scaleX += velocityScaleX * dt

            val fy = -stiffness * (scaleY - target.scaleY) - damping * velocityScaleY
            velocityScaleY += fy * dt
            scaleY += velocityScaleY * dt

            val fdx = -stiffness * (driftX - target.driftX) - damping * velocityDriftX
            velocityDriftX += fdx * dt
            driftX += velocityDriftX * dt

            val fdy = -stiffness * (driftY - target.driftY) - damping * velocityDriftY
            velocityDriftY += fdy * dt
            driftY += velocityDriftY * dt
        }
    }

    companion object {
        const val SubStepSec = 1f / 480f
        const val MaxFrameDeltaSec = 0.1f
        const val ScalePositionEpsilon = 0.0005f
        const val DriftPositionEpsilon = 0.01f
        const val ScaleVelocityEpsilon = 0.005f
        const val DriftVelocityEpsilon = 0.1f
    }
}

internal data class LiquidLensSample(val centerX: Float, val width: Float, val height: Float)

@Composable
internal fun rememberLiquidLensFlex(
    isMoving: () -> Boolean,
    isLifted: () -> Boolean,
    sample: () -> LiquidLensSample?,
): State<LiquidLensFlexTarget> {
    val motion = remember { LiquidLensMotion() }
    val animator = remember { LiquidLensFlexAnimator() }
    val rendered = remember { mutableStateOf(LiquidLensFlexTarget.Identity) }
    val latestMoving = rememberUpdatedState(isMoving)
    val latestLifted = rememberUpdatedState(isLifted)
    val latestSample = rememberUpdatedState(sample)
    LaunchedEffect(Unit) {
        while (true) {
            // Hold without movement: suspend rather than keep a frame callback alive.
            snapshotFlow { latestMoving.value() }.first { it }
            motion.reset()
            var previousNanos: Long? = null
            while (true) {
                val frame = withFrameNanos { it }
                val elapsed = previousNanos?.let { (frame - it) / 1_000_000_000f } ?: 0f
                previousNanos = frame
                val pose = latestSample.value()
                val moving = latestMoving.value()
                if (pose == null) {
                    motion.reset()
                    animator.reset()
                    rendered.value = LiquidLensFlexTarget.Identity
                    if (!moving) break
                    continue
                }
                val spec = LiquidLensFlexSpec.forSize(pose.width, pose.height)
                val tracking = moving || latestLifted.value()
                val target = if (tracking) {
                    motion.add(pose.centerX, 0f, elapsed)
                    LiquidLensFlexTarget.compute(
                        motion.velocityX, 0f, motion.accelerationX, 0f, pose.width, pose.height, spec,
                    )
                } else {
                    motion.reset()
                    LiquidLensFlexTarget.Identity
                }
                animator.step(target, spec, tracking, elapsed)
                if (!moving && animator.isSettled && abs(motion.velocityX) < 1f && abs(motion.accelerationX) < 1f) {
                    animator.reset()
                    rendered.value = LiquidLensFlexTarget.Identity
                    break
                }
                rendered.value = LiquidLensFlexTarget(animator.scaleX, animator.scaleY, animator.driftX, animator.driftY)
            }
        }
    }
    return rendered
}

private fun lerp(start: Float, end: Float, fraction: Float): Float =
    start + (end - start) * fraction

private fun direction(value: Float): Float = when {
    value > 0f -> 1f
    value < 0f -> -1f
    else -> 0f
}
