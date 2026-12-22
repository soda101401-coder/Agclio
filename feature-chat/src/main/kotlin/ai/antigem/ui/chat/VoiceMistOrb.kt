package ai.antigem.ui.chat

import ai.antigem.core.voice.VoiceSessionPhase
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.exp
import kotlin.math.sin

@Immutable
internal data class VoiceOrbPalette(
    val primary: Color,
    val secondary: Color,
    val soft: Color
)

internal fun voiceOrbPaletteFor(
    agent: AgentKind?,
    phase: VoiceSessionPhase,
    isMuted: Boolean
): VoiceOrbPalette = when {
    phase == VoiceSessionPhase.ERROR -> VoiceOrbPalette(
        primary = Color(0xFFD64545),
        secondary = Color(0xFFE87068),
        soft = Color(0xFFF4A8A4)
    )
    isMuted -> VoiceOrbPalette(
        primary = Color(0xFF8E8E98),
        secondary = Color(0xFFA8A8B2),
        soft = Color(0xFFC4C4CC)
    )
    agent == AgentKind.DSH -> VoiceOrbPalette(
        primary = Color(0xFF3B6FD4),
        secondary = Color(0xFF4EA8DE),
        soft = Color(0xFF98C2F0)
    )
    agent == AgentKind.CLAUDE -> VoiceOrbPalette(
        primary = Color(0xFFC47B56),
        secondary = Color(0xFFD89E70),
        soft = Color(0xFFECC6A4)
    )
    agent == AgentKind.CODEX || agent == AgentKind.OPENCODE -> VoiceOrbPalette(
        primary = Color(0xFF468F82),
        secondary = Color(0xFF5CA8B2),
        soft = Color(0xFFA0D4CA)
    )
    else -> VoiceOrbPalette(
        primary = Color(0xFF5B82C4),
        secondary = Color(0xFF8A7ECE),
        soft = Color(0xFFA4C4EE)
    )
}

/**
 * Hollow luminous halo ring centerpiece for the Agclio / Dot voice call stage.
 * Adapts cleanly to both Light and Dark/OLED Agclio surfaces while preserving
 * smooth amplitude breathing, rotating silk sweep light, acoustic echo ripples,
 * and tap-to-interrupt haptic feedback.
 *
 * Reads audio amplitude strictly via [amplitudeProvider] inside the frame loop
 * and Draw phase (`drawWithCache`) with cached gradient brushes to avoid
 * 50Hz recomposition and per-frame shader allocations.
 */
@Composable
internal fun VoiceMistOrb(
    phase: VoiceSessionPhase,
    amplitudeProvider: () -> Float,
    isMuted: Boolean,
    activeAgent: AgentKind?,
    reducedMotion: Boolean,
    interruptDescription: String?,
    onInterrupt: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 236.dp
) {
    val haptics = LocalHapticFeedback.current
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val targetPalette = remember(activeAgent, phase, isMuted) {
        voiceOrbPaletteFor(activeAgent, phase, isMuted)
    }
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.NORMAL, reducedMotion)
    val primaryColor by animateColorAsState(targetPalette.primary, colorSpec, label = "voice_halo_primary")
    val secondaryColor by animateColorAsState(targetPalette.secondary, colorSpec, label = "voice_halo_secondary")
    val softColor by animateColorAsState(targetPalette.soft, colorSpec, label = "voice_halo_soft")

    val currentAmplitudeProvider by rememberUpdatedState(amplitudeProvider)
    val currentPhase by rememberUpdatedState(phase)
    val currentIsMuted by rememberUpdatedState(isMuted)

    val smoothLevelState = remember { mutableFloatStateOf(0f) }
    val elapsedSecondsState = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(reducedMotion, phase == VoiceSessionPhase.IDLE) {
        if (phase == VoiceSessionPhase.IDLE) {
            smoothLevelState.floatValue = 0f
            return@LaunchedEffect
        }
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos).coerceAtMost(50_000_000L)) / 1_000_000_000f
                    val activePhase = currentPhase
                    val muted = currentIsMuted
                    val target = if (muted || activePhase == VoiceSessionPhase.ERROR) {
                        0f
                    } else {
                        currentAmplitudeProvider().coerceIn(0f, 1f)
                    }
                    val current = smoothLevelState.floatValue
                    val nextLevel = if (reducedMotion) {
                        target
                    } else {
                        val factor = 1f - exp(-18f * dt)
                        current + (target - current) * factor
                    }
                    smoothLevelState.floatValue = nextLevel
                    if (!reducedMotion) {
                        val speed = when {
                            muted || activePhase == VoiceSessionPhase.ERROR -> 0.25f
                            activePhase == VoiceSessionPhase.SPEAKING -> 1.35f + nextLevel * 0.80f
                            activePhase == VoiceSessionPhase.THINKING || activePhase == VoiceSessionPhase.CONNECTING -> 1.50f
                            else -> 0.72f + nextLevel * 0.35f
                        }
                        elapsedSecondsState.floatValue = (elapsedSecondsState.floatValue + dt * speed) % 10_000f
                    }
                }
                lastNanos = now
            }
        }
    }

    val canInterrupt = phase == VoiceSessionPhase.SPEAKING
    val tapInteraction = remember { MutableInteractionSource() }
    val orbModifier = modifier
        .size(size)
        .then(
            if (canInterrupt) {
                Modifier
                    .semantics {
                        if (!interruptDescription.isNullOrBlank()) {
                            contentDescription = interruptDescription
                        }
                    }
                    .clickable(
                        interactionSource = tapInteraction,
                        indication = null,
                        role = Role.Button
                    ) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onInterrupt()
                    }
            } else {
                Modifier
            }
        )

    Box(modifier = orbModifier, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val cx = this.size.width * 0.5f
                    val cy = this.size.height * 0.5f
                    val center = Offset(cx, cy)
                    val baseRadius = this.size.minDimension * 0.295f
                    val bloomSweep = Brush.sweepGradient(
                        colorStops = arrayOf(
                            0.00f to primaryColor,
                            0.35f to secondaryColor.copy(alpha = 0.85f),
                            0.70f to softColor.copy(alpha = 0.92f),
                            1.00f to primaryColor
                        ),
                        center = center
                    )
                    val ringSweep = Brush.sweepGradient(
                        colorStops = arrayOf(
                            0.00f to primaryColor.copy(alpha = 0.96f),
                            0.32f to secondaryColor.copy(alpha = 0.84f),
                            0.62f to softColor.copy(alpha = if (isDark) 0.96f else 0.78f),
                            0.85f to primaryColor.copy(alpha = 0.48f),
                            1.00f to primaryColor.copy(alpha = 0.96f)
                        ),
                        center = center
                    )
                    val innerEdgeColor = if (isDark) Color.White.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.85f)
                    val innerEdgeStroke = Stroke(width = 1.dp.toPx())
                    val echoStroke = Stroke(width = 1.25.dp.toPx())

                    onDrawBehind {
                        val smoothLevel = smoothLevelState.floatValue
                        val elapsedSeconds = elapsedSecondsState.floatValue
                        val breath = 1f + sin(elapsedSeconds * 1.4f) * 0.015f + smoothLevel * 0.075f
                        val ringRadius = baseRadius * breath

                        // 1. Soft diffused outer aura around the hollow ring (cached brush with draw-time alpha)
                        val bloomAlpha = (if (isDark) 0.16f + smoothLevel * 0.10f else 0.11f + smoothLevel * 0.07f)
                            .coerceIn(0f, 1f)
                        val bloomRotDeg = (elapsedSeconds * 52f) % 360f
                        rotate(degrees = bloomRotDeg, pivot = center) {
                            drawCircle(
                                brush = bloomSweep,
                                radius = ringRadius,
                                center = center,
                                alpha = bloomAlpha,
                                style = Stroke(width = (24.dp + (10f * smoothLevel).dp).toPx())
                            )
                            drawCircle(
                                brush = bloomSweep,
                                radius = ringRadius,
                                center = center,
                                alpha = bloomAlpha,
                                style = Stroke(width = (13.dp + (6f * smoothLevel).dp).toPx())
                            )
                        }

                        // 2. Delicate expanding acoustic echo ring when listening / thinking / speaking
                        if (currentPhase != VoiceSessionPhase.ERROR && !currentIsMuted && !reducedMotion) {
                            val pulseT = (elapsedSeconds * 0.36f) % 1f
                            val echoRadius = ringRadius + (18.dp + (14f * smoothLevel).dp).toPx() * pulseT
                            val echoAlpha = (1f - pulseT) * (1f - pulseT) * (if (isDark) 0.32f else 0.24f)
                            drawCircle(
                                color = primaryColor.copy(alpha = echoAlpha),
                                radius = echoRadius,
                                center = center,
                                style = echoStroke
                            )
                        }

                        // 3. Primary precision hollow luminous ring with smooth rotating silk sweep
                        val ringRotDeg = (elapsedSeconds * 66f) % 360f
                        val ringStrokeWidth = (3.6.dp + (2.2f * smoothLevel).dp).toPx()
                        rotate(degrees = ringRotDeg, pivot = center) {
                            drawCircle(
                                brush = ringSweep,
                                radius = ringRadius,
                                center = center,
                                style = Stroke(width = ringStrokeWidth, cap = StrokeCap.Round)
                            )
                        }

                        // 4. Inner hairline specular glass edge
                        drawCircle(
                            color = innerEdgeColor,
                            radius = ringRadius - ringStrokeWidth * 0.55f,
                            center = center,
                            style = innerEdgeStroke
                        )
                    }
                }
        )
    }
}

@Composable
internal fun VoiceAmbientBottomGlow(
    phase: VoiceSessionPhase,
    amplitudeProvider: () -> Float,
    isMuted: Boolean,
    activeAgent: AgentKind?,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val palette = remember(activeAgent, phase, isMuted) {
        voiceOrbPaletteFor(activeAgent, phase, isMuted)
    }
    val primaryColor by animateColorAsState(
        targetValue = palette.primary,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.NORMAL, reducedMotion),
        label = "voice_bottom_glow_primary"
    )
    val secondaryColor by animateColorAsState(
        targetValue = palette.secondary,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.NORMAL, reducedMotion),
        label = "voice_bottom_glow_secondary"
    )
    val baseAlpha = if (isDark) 0.18f else 0.10f
    val currentAmplitudeProvider by rememberUpdatedState(amplitudeProvider)
    val currentPhase by rememberUpdatedState(phase)
    val currentIsMuted by rememberUpdatedState(isMuted)
    val intensityState = remember { mutableFloatStateOf(baseAlpha * 0.85f) }

    LaunchedEffect(reducedMotion, baseAlpha) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos).coerceAtMost(50_000_000L)) / 1_000_000_000f
                    val amp = currentAmplitudeProvider().coerceIn(0f, 1f)
                    val activePhase = currentPhase
                    val target = when {
                        activePhase == VoiceSessionPhase.ERROR || currentIsMuted -> 0.03f
                        activePhase == VoiceSessionPhase.SPEAKING -> baseAlpha + 0.06f + amp * 0.16f
                        activePhase == VoiceSessionPhase.LISTENING -> baseAlpha + amp * 0.14f
                        else -> baseAlpha * 0.85f
                    }
                    val current = intensityState.floatValue
                    intensityState.floatValue = if (reducedMotion) {
                        target
                    } else {
                        val factor = 1f - exp(-10f * dt)
                        current + (target - current) * factor
                    }
                }
                lastNanos = now
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val centerX = size.width * 0.5f
                val bottomY = size.height * 1.04f
                val center = Offset(centerX, bottomY)
                val radius = size.width * 0.82f
                val glowBrush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.00f to primaryColor,
                        0.55f to secondaryColor.copy(alpha = 0.42f),
                        1.00f to Color.Transparent
                    ),
                    center = center,
                    radius = radius
                )
                onDrawBehind {
                    val intensity = intensityState.floatValue.coerceIn(0f, 1f)
                    scale(scaleX = 1.30f, scaleY = 0.54f, pivot = center) {
                        drawCircle(
                            brush = glowBrush,
                            center = center,
                            radius = radius,
                            alpha = intensity
                        )
                    }
                }
            }
    )
}
