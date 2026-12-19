package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoiceSessionPhase
import ai.antigem.core.voice.VoiceSessionState
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsIcon
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

@Composable
internal fun ChatVoiceOverlayHost(
    visible: Boolean,
    state: VoiceSessionState,
    onToggleMute: () -> Unit,
    onInterrupt: () -> Unit,
    onSubmit: () -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null
) {
    val reducedMotion = AgclioDesign.reducedMotion
    BackHandler(enabled = visible) { onEnd() }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.NORMAL, reducedMotion)) +
            scaleIn(
                initialScale = 0.96f,
                animationSpec = AppMotion.Springs.gentle(reducedMotion)
            ),
        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
            scaleOut(
                targetScale = 0.96f,
                animationSpec = AppMotion.Springs.snappy(reducedMotion)
            ),
        modifier = modifier
            .fillMaxSize()
            .zIndex(30f)
    ) {
        val bgColor = MaterialTheme.colorScheme.background.copy(alpha = 0.97f)
        val highContrastBg = dsHighContrastFill()
        val highContrastFg = dsOnHighContrastFill()
        val cardFill = dsMaterialCardColor(MaterialTheme.colorScheme.surfaceContainerHigh)
        val controlFill = dsMaterialCardColor(MaterialTheme.colorScheme.surfaceContainerHighest)

        Box(
            modifier = Modifier.fillMaxSize().background(bgColor).pointerInput(Unit) {
                // The voice overlay must block taps on the conversation behind it.
                awaitPointerEventScope { while (true) awaitPointerEvent() }
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header: title + engine chip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsIcon(
                            kind = DsIconKind.AudioWave,
                            contentDescription = null,
                            size = 20.dp,
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.voice_mode_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    VoiceEngineChip(engine = state.engine)
                }

                Spacer(Modifier.height(20.dp))

                // Phase status badge
                if (state.isMuted && state.phase != VoiceSessionPhase.ERROR) {
                    DsStatusPill(label = stringResource(R.string.voice_muted))
                } else {
                    VoicePhaseBadge(phase = state.phase)
                }

                // Center reactive voice orb
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    VoiceLevelOrb(
                        phase = state.phase,
                        amplitude = when (state.phase) {
                            VoiceSessionPhase.SPEAKING -> state.outputAmplitude
                            VoiceSessionPhase.LISTENING -> if (state.isMuted) 0f else state.inputAmplitude
                            else -> 0f
                        },
                        isMuted = state.isMuted,
                        reducedMotion = reducedMotion
                    )
                }

                // Live transcripts & status detail
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.9f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!state.error.isNullOrBlank()) {
                        DsCard(
                            cornerRadius = AgclioDesign.radii.md,
                            containerColor = AppColors.danger.copy(alpha = 0.12f),
                            borderColor = AppColors.danger.copy(alpha = 0.35f),
                            contentPadding = PaddingValues(0.dp),
                            flat = true
                        ) {
                            Text(
                                text = state.error.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.danger,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    }

                    if (state.userTranscript.isNotBlank()) {
                        TranscriptCard(
                            text = state.userTranscript,
                            containerColor = controlFill,
                            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            alignment = Alignment.End
                        )
                    }

                    if (state.assistantTranscript.isNotBlank()) {
                        TranscriptCard(
                            text = state.assistantTranscript,
                            containerColor = cardFill,
                            textColor = MaterialTheme.colorScheme.onSurface,
                            alignment = Alignment.Start
                        )
                    }

                    if (!state.statusDetail.isNullOrBlank() && state.error.isNullOrBlank() && !state.isMuted) {
                        Text(
                            text = state.statusDetail.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )
                    }
                }

                Spacer(Modifier.height(24.dp))

                // Bottom control bar: Mute/Unmute (hidden on error), Retry (optional on error), Submit/Interrupt, End
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.phase != VoiceSessionPhase.ERROR) {
                        val muteBg = if (state.isMuted) highContrastBg else controlFill
                        val muteFg = if (state.isMuted) highContrastFg else MaterialTheme.colorScheme.onSurface
                        DsCircleIconButton(
                            icon = if (state.isMuted) DsRoundedIcons.MicOff else DsRoundedIcons.Mic,
                            contentDescription = stringResource(
                                if (state.isMuted) R.string.voice_mode_unmute else R.string.voice_mode_mute
                            ),
                            onClick = onToggleMute,
                            size = 56.dp,
                            iconSize = 24.dp,
                            containerColor = muteBg,
                            contentColor = muteFg,
                            border = BorderStroke(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        )
                    } else if (onRetry != null) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Refresh,
                            contentDescription = stringResource(R.string.shared_tools_retry),
                            onClick = onRetry,
                            size = 56.dp,
                            iconSize = 24.dp,
                            containerColor = controlFill,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            border = BorderStroke(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        )
                    }

                    if (state.manualSend && state.phase == VoiceSessionPhase.LISTENING && !state.isMuted) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Send,
                            contentDescription = stringResource(R.string.voice_mode_submit),
                            onClick = onSubmit,
                            size = 56.dp, iconSize = 22.dp,
                            containerColor = highContrastBg, contentColor = highContrastFg, border = null
                        )
                    }
                    if (state.phase == VoiceSessionPhase.SPEAKING) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Stop,
                            contentDescription = stringResource(R.string.voice_mode_interrupt),
                            onClick = onInterrupt,
                            size = 56.dp,
                            iconSize = 22.dp,
                            containerColor = controlFill,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            border = BorderStroke(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        )
                    }

                    DsCircleIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.voice_mode_end),
                        onClick = onEnd,
                        size = 64.dp,
                        iconSize = 26.dp,
                        containerColor = AppColors.danger,
                        contentColor = Color.White,
                        border = null
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceEngineChip(
    engine: VoiceModeEngine
) {
    val labelRes = when (engine) {
        VoiceModeEngine.AUTO -> R.string.voice_engine_auto
        VoiceModeEngine.AGENT_CASCADED -> R.string.voice_engine_cascaded
        VoiceModeEngine.AGY_NATIVE -> R.string.voice_engine_agy_native
        VoiceModeEngine.CODEX_NATIVE -> R.string.voice_engine_codex_native
        VoiceModeEngine.OPENAI_REALTIME -> R.string.voice_engine_openai_realtime
        VoiceModeEngine.GEMINI_LIVE -> R.string.voice_engine_gemini_live
    }
    DsStatusPill(label = stringResource(labelRes))
}

@Composable
private fun VoicePhaseBadge(phase: VoiceSessionPhase) {
    val (labelRes, dotColor) = when (phase) {
        VoiceSessionPhase.CONNECTING -> R.string.voice_mode_connecting to AppColors.warning
        VoiceSessionPhase.LISTENING -> R.string.voice_mode_listening to MaterialTheme.colorScheme.primary
        VoiceSessionPhase.THINKING -> R.string.voice_mode_thinking to AppColors.warning
        VoiceSessionPhase.SPEAKING -> R.string.voice_mode_speaking to MaterialTheme.colorScheme.primary
        VoiceSessionPhase.INTERRUPTED -> R.string.voice_mode_interrupted to AppColors.warning
        VoiceSessionPhase.ERROR -> R.string.voice_error to AppColors.danger
        VoiceSessionPhase.IDLE -> R.string.voice_mode_title to MaterialTheme.colorScheme.onSurfaceVariant
    }
    DsStatusPill(label = stringResource(labelRes), dotColor = dotColor)
}

@Composable
private fun VoiceLevelOrb(
    phase: VoiceSessionPhase,
    amplitude: Float,
    isMuted: Boolean,
    reducedMotion: Boolean
) {
    val clampedLevel = amplitude.coerceIn(0f, 1f)
    val smoothLevel by animateFloatAsState(
        targetValue = clampedLevel,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "voice_orb_level"
    )
    val pulse = if (reducedMotion) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "voice_orb_pulse")
        val value by transition.animateFloat(
            initialValue = 0.95f,
            targetValue = 1.05f,
            animationSpec = infiniteRepeatable(
                animation = AppMotion.standardTween(AppMotion.Durations.SKELETON_CYCLE),
                repeatMode = RepeatMode.Reverse
            ),
            label = "voice_orb_breathe"
        )
        value
    }

    val primary = when {
        phase == VoiceSessionPhase.ERROR -> AppColors.danger
        isMuted -> MaterialTheme.colorScheme.onSurfaceVariant
        phase == VoiceSessionPhase.THINKING || phase == VoiceSessionPhase.CONNECTING -> AppColors.warning
        else -> MaterialTheme.colorScheme.primary
    }

    Box(
        modifier = Modifier.size(220.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val baseRadius = size.minDimension * 0.28f
            val outerScale = pulse + smoothLevel * 0.45f
            val midScale = 0.92f + smoothLevel * 0.28f

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = 0.22f), Color.Transparent)
                ),
                radius = baseRadius * outerScale * 1.45f
            )
            drawCircle(
                color = primary.copy(alpha = 0.16f + smoothLevel * 0.12f),
                radius = baseRadius * midScale * 1.18f
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = 0.95f), primary.copy(alpha = 0.72f))
                ),
                radius = baseRadius * (0.94f + smoothLevel * 0.16f)
            )
        }
        DsIcon(
            kind = when {
                isMuted -> DsIconKind.MicOff
                phase == VoiceSessionPhase.SPEAKING -> DsIconKind.AudioWave
                else -> DsIconKind.Mic
            },
            contentDescription = null,
            size = 34.dp,
            tint = Color.White
        )
    }
}

@Composable
private fun TranscriptCard(
    text: String,
    containerColor: Color,
    textColor: Color,
    alignment: Alignment.Horizontal
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment
    ) {
        DsCard(
            cornerRadius = AgclioDesign.radii.lg,
            containerColor = containerColor,
            borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            contentPadding = PaddingValues(0.dp),
            flat = true
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = textColor,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }
    }
}
