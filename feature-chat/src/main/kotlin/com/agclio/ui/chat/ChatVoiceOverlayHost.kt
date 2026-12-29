package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.core.voice.VoiceModeEngine
import com.agclio.core.voice.VoiceSessionPhase
import com.agclio.core.voice.VoiceSessionState
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOnHighContrastFill
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun ChatVoiceOverlayHost(
    visible: Boolean,
    state: VoiceSessionState,
    onToggleMute: () -> Unit,
    onInterrupt: () -> Unit,
    onSubmit: () -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    activeVoiceName: String = "",
    availableVoices: List<String> = emptyList(),
    captionsVisible: Boolean = true,
    onSelectVoice: (String) -> Unit = {},
    onToggleCaptions: () -> Unit = {},
    onToggleDiscussOnly: () -> Unit = {},
    onMinimize: () -> Unit = {},
    onOpenVoiceSettings: () -> Unit = {},
    activeAgent: AgentKind? = null,
    callTitle: String? = null,
    onSendTextInCall: ((String) -> Boolean)? = null,
    inputAmplitudeFlow: StateFlow<Float>? = null,
    outputAmplitudeFlow: StateFlow<Float>? = null,
    previewingVoice: String? = null,
    onPreviewVoice: ((String) -> Unit)? = null,
    onStopVoicePreview: () -> Unit = {},
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val haptics = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    var voicePicker by remember { mutableStateOf<Any?>(null) }
    val currentCallVisible by rememberUpdatedState(visible)
    val currentVoiceChoices by rememberUpdatedState(availableVoices)
    var quickNote by remember { mutableStateOf("") }

    LaunchedEffect(visible, availableVoices.isEmpty()) {
        if (!visible || availableVoices.isEmpty()) {
            voicePicker = null
        }
        if (!visible) {
            quickNote = ""
        }
    }

    BackHandler(enabled = visible) {
        if (voicePicker != null) {
            voicePicker = null
        } else if (state.phase == VoiceSessionPhase.ERROR) {
            onEnd()
        } else {
            onMinimize()
        }
    }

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
        val stageBg = MaterialTheme.colorScheme.background
        val controlFill = MaterialTheme.colorScheme.surface
        val fieldFill = MaterialTheme.colorScheme.surfaceContainerLow
        val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        val primaryInk = MaterialTheme.colorScheme.onSurface
        val secondaryInk = MaterialTheme.colorScheme.onSurfaceVariant
        val highContrastBg = dsHighContrastFill()
        val highContrastFg = dsOnHighContrastFill()

        val effectiveVoiceName = activeVoiceName.ifBlank { availableVoices.firstOrNull().orEmpty() }
        val activeAmplitudeState = remember { mutableFloatStateOf(0f) }
        val amplitudeProvider = remember { { activeAmplitudeState.floatValue } }
        val useOutputFlow = state.phase == VoiceSessionPhase.SPEAKING
        val useInputFlow = state.phase == VoiceSessionPhase.LISTENING && !state.isMuted
        LaunchedEffect(useOutputFlow, useInputFlow, inputAmplitudeFlow, outputAmplitudeFlow) {
            when {
                useOutputFlow -> {
                    val direct = outputAmplitudeFlow
                    if (direct != null) {
                        direct.collect { activeAmplitudeState.floatValue = it }
                    } else {
                        VoiceAmplitudeBus.outputFlow.collectLatest { flow ->
                            flow.collect { activeAmplitudeState.floatValue = it }
                        }
                    }
                }
                useInputFlow -> {
                    val direct = inputAmplitudeFlow
                    if (direct != null) {
                        direct.collect { activeAmplitudeState.floatValue = it }
                    } else {
                        VoiceAmplitudeBus.inputFlow.collectLatest { flow ->
                            flow.collect { activeAmplitudeState.floatValue = it }
                        }
                    }
                }
                else -> activeAmplitudeState.floatValue = 0f
            }
        }
        val canSendQuickText = onSendTextInCall != null &&
            state.engine == VoiceModeEngine.AGENT_CASCADED &&
            state.phase != VoiceSessionPhase.ERROR
        val phaseDotColor = when {
            state.phase == VoiceSessionPhase.ERROR -> AppColors.danger
            state.isReconnecting -> AppColors.warning
            state.isMuted -> secondaryInk
            state.phase == VoiceSessionPhase.THINKING || state.phase == VoiceSessionPhase.CONNECTING -> AppColors.warning
            else -> voiceOrbPaletteFor(activeAgent, state.phase, state.isMuted).primary
        }
        val subtitleHint = when {
            state.phase == VoiceSessionPhase.ERROR -> null
            state.isReconnecting -> stringResource(R.string.voice_upgrade_reconnecting)
            state.isMuted -> stringResource(R.string.voice_muted)
            state.phase == VoiceSessionPhase.SPEAKING -> stringResource(R.string.voice_call_tap_to_interrupt)
            state.phase == VoiceSessionPhase.LISTENING -> state.teamUpdate ?: state.statusDetail ?: stringResource(R.string.voice_mode_listening)
            else -> state.statusDetail ?: state.teamUpdate ?: stringResource(voicePhaseLabelRes(state.phase))
        }
        val displayTitle = callTitle?.takeIf { it.isNotBlank() } ?: stringResource(R.string.voice_mode_title)

        val submitQuickNote = {
            val trimmed = quickNote.trim()
            if (trimmed.isNotEmpty() && onSendTextInCall != null) {
                if (onSendTextInCall(trimmed)) {
                    quickNote = ""
                    focusManager.clearFocus()
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(stageBg)
                .pointerInput(Unit) {
                    // Block taps from leaking to the chat screen behind the call stage.
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                }
        ) {
            // Subtle bottom aurora edge glow synced with active agent & audio amplitude
            VoiceAmbientBottomGlow(
                phase = state.phase,
                amplitudeProvider = amplitudeProvider,
                isMuted = state.isMuted,
                activeAgent = activeAgent,
                reducedMotion = reducedMotion,
                modifier = Modifier.fillMaxSize()
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Minimal 2-element Agclio header: left minimize circle | right unified capsule
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.phase != VoiceSessionPhase.ERROR) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Down,
                            contentDescription = stringResource(R.string.voice_upgrade_minimize),
                            onClick = onMinimize,
                            size = 42.dp,
                            iconSize = 18.dp,
                            containerColor = controlFill,
                            contentColor = primaryInk,
                            border = null,
                            separatedSurface = true
                        )
                    } else {
                        Spacer(Modifier.size(42.dp))
                    }

                    VoiceTopActionCapsule(
                        captionsVisible = captionsVisible,
                        voiceName = effectiveVoiceName.takeIf { availableVoices.isNotEmpty() },
                        containerColor = controlFill,
                        borderColor = borderColor,
                        primaryInk = primaryInk,
                        secondaryInk = secondaryInk,
                        onToggleCaptions = onToggleCaptions,
                        onOpenVoiceOrSettings = {
                            if (availableVoices.isNotEmpty()) {
                                voicePicker = Any()
                            } else {
                                onMinimize()
                                onOpenVoiceSettings()
                            }
                        }
                    )
                }

                if (state.engine == VoiceModeEngine.AGENT_CASCADED && state.phase != VoiceSessionPhase.ERROR) {
                    Spacer(Modifier.height(10.dp))
                    PhoneCallBadges(state, onToggleDiscussOnly)
                }

                // Hero center stage: hollow luminous halo ring + identity & status cleanly below
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        VoiceMistOrb(
                            phase = state.phase,
                            amplitudeProvider = amplitudeProvider,
                            isMuted = state.isMuted,
                            activeAgent = activeAgent,
                            reducedMotion = reducedMotion,
                            interruptDescription = stringResource(R.string.voice_call_tap_to_interrupt),
                            onInterrupt = onInterrupt,
                            size = 236.dp
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(phaseDotColor)
                            )
                            Text(
                                text = displayTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = primaryInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!subtitleHint.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = subtitleHint,
                                style = MaterialTheme.typography.labelMedium,
                                color = secondaryInk,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 24.dp)
                            )
                        }
                    }
                }

                // Floating unboxed live captions or error setup cards
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 68.dp, max = 160.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.Bottom),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (state.phase == VoiceSessionPhase.ERROR && state.needsVoiceModelSetup) {
                        DsCard(
                            cornerRadius = AgclioDesign.radii.lg,
                            containerColor = controlFill,
                            borderColor = borderColor,
                            contentPadding = PaddingValues(0.dp),
                            flat = true
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.voice_model_guide_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = primaryInk,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = state.error ?: stringResource(R.string.voice_call_model_guide_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = secondaryInk,
                                    textAlign = TextAlign.Center
                                )
                                DsActionPair(
                                    secondaryLabel = stringResource(R.string.voice_model_guide_dismiss),
                                    primaryLabel = stringResource(R.string.voice_model_guide_action),
                                    onSecondary = onEnd,
                                    onPrimary = {
                                        onEnd()
                                        onOpenVoiceSettings()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    } else if (!state.error.isNullOrBlank()) {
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
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    } else if (captionsVisible) {
                        if (state.userTranscript.isNotBlank()) {
                            Text(
                                text = state.userTranscript,
                                style = MaterialTheme.typography.bodyMedium,
                                color = secondaryInk,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp)
                            )
                        }
                        if (state.assistantTranscript.isNotBlank()) {
                            Text(
                                text = state.assistantTranscript,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = primaryInk,
                                textAlign = TextAlign.Center,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                // Bottom 3-part control bar: quick-text capsule | mute | high-contrast × end
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canSendQuickText) {
                        VoiceQuickTextCapsule(
                            value = quickNote,
                            onValueChange = { quickNote = it },
                            onSend = submitQuickNote,
                            containerColor = fieldFill,
                            borderColor = borderColor,
                            primaryInk = primaryInk,
                            secondaryInk = secondaryInk,
                            sendFill = highContrastBg,
                            sendInk = highContrastFg,
                            modifier = Modifier.weight(1f)
                        )
                    } else if (state.phase == VoiceSessionPhase.ERROR && onRetry != null) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Refresh,
                            contentDescription = stringResource(R.string.shared_tools_retry),
                            onClick = onRetry,
                            size = 54.dp,
                            iconSize = 23.dp,
                            containerColor = controlFill,
                            contentColor = primaryInk,
                            border = null,
                            separatedSurface = true
                        )
                    }

                    if (state.manualSend && state.phase == VoiceSessionPhase.LISTENING && !state.isMuted) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Send,
                            contentDescription = stringResource(R.string.voice_mode_submit),
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSubmit()
                            },
                            size = 54.dp,
                            iconSize = 21.dp,
                            containerColor = highContrastBg,
                            contentColor = highContrastFg,
                            border = null
                        )
                    }

                    if (state.phase != VoiceSessionPhase.ERROR) {
                        DsCircleIconButton(
                            icon = if (state.isMuted) DsRoundedIcons.MicOff else DsRoundedIcons.Mic,
                            contentDescription = stringResource(
                                if (state.isMuted) R.string.voice_mode_unmute else R.string.voice_mode_mute
                            ),
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleMute()
                            },
                            size = 54.dp,
                            iconSize = 22.dp,
                            containerColor = if (state.isMuted) highContrastBg else controlFill,
                            contentColor = if (state.isMuted) highContrastFg else primaryInk,
                            border = null,
                            separatedSurface = !state.isMuted
                        )
                    }

                    // High-contrast circular × end button matching Agclio's ink/surface contrast
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.voice_mode_end),
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onEnd()
                        },
                        size = 58.dp,
                        iconSize = 23.dp,
                        containerColor = highContrastBg,
                        contentColor = highContrastFg,
                        border = null
                    )
                }
            }

            // In-overlay voice selector bottom sheet
            val picker = voicePicker
            if (visible && picker != null && availableVoices.isNotEmpty()) {
                androidx.compose.runtime.DisposableEffect(picker) {
                    onDispose { onStopVoicePreview() }
                }
                val dismissPicker: () -> Unit = { if (voicePicker === picker) voicePicker = null }
                VoicePickerSheet(
                    voices = availableVoices,
                    selectedVoice = effectiveVoiceName,
                    onSelect = { voice ->
                        if (currentCallVisible && picker != null && voicePicker === picker &&
                            voice in currentVoiceChoices) {
                            voicePicker = null
                            onSelectVoice(voice)
                        }
                    },
                    onDismiss = dismissPicker,
                    previewingVoice = previewingVoice,
                    onPreview = onPreviewVoice
                )
            }
        }
    }
}
