package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsFloatingControlBorder
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.core.resources.R
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoiceSessionPhase
import ai.antigem.core.voice.VoiceSessionState
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIcon
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
    onSendTextInCall: ((String) -> Boolean)? = null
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
        val controlFill = dsMaterialCardColor(MaterialTheme.colorScheme.surface)
        val fieldFill = dsMaterialCardColor(MaterialTheme.colorScheme.surfaceContainerLow)
        val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        val primaryInk = MaterialTheme.colorScheme.onSurface
        val secondaryInk = MaterialTheme.colorScheme.onSurfaceVariant
        val highContrastBg = dsHighContrastFill()
        val highContrastFg = dsOnHighContrastFill()

        val effectiveVoiceName = activeVoiceName.ifBlank { availableVoices.firstOrNull().orEmpty() }
        val activeAmplitude = when (state.phase) {
            VoiceSessionPhase.SPEAKING -> state.outputAmplitude
            VoiceSessionPhase.LISTENING -> if (state.isMuted) 0f else state.inputAmplitude
            else -> 0f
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
                amplitude = activeAmplitude,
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
                            border = BorderStroke(AgclioDesign.borders.hairline, borderColor)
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
                            amplitude = activeAmplitude,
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
                                    text = stringResource(R.string.voice_call_model_guide_body),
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
                            border = BorderStroke(AgclioDesign.borders.hairline, borderColor)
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
                            border = if (state.isMuted) null else BorderStroke(AgclioDesign.borders.hairline, borderColor)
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
            val pickerVisible = picker != null && availableVoices.isNotEmpty()
            AnimatedVisibility(
                visible = pickerVisible,
                enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)),
                exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)),
                modifier = Modifier.fillMaxSize().then(
                    if (visible && pickerVisible) Modifier
                    else Modifier.clearAndSetSemantics { hideFromAccessibility() }
                )
            ) {
                val dismissPicker: () -> Unit = { if (voicePicker === picker) voicePicker = null }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.42f))
                        .clickable(onClick = dismissPicker),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    AnimatedVisibility(
                        visible = pickerVisible,
                        enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
                        exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut()
                    ) {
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
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = false) {}
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceTopActionCapsule(
    captionsVisible: Boolean,
    voiceName: String?,
    containerColor: Color,
    borderColor: Color,
    primaryInk: Color,
    secondaryInk: Color,
    onToggleCaptions: () -> Unit,
    onOpenVoiceOrSettings: () -> Unit
) {
    val captionDesc = stringResource(
        if (captionsVisible) R.string.voice_upgrade_captions_hide else R.string.voice_upgrade_captions_show
    )
    val pickerDesc = if (voiceName != null) {
        stringResource(R.string.voice_upgrade_pick_voice)
    } else {
        stringResource(R.string.voice_call_settings)
    }

    Row(
        modifier = Modifier
            .height(42.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(containerColor)
            .border(AgclioDesign.borders.hairline, borderColor, RoundedCornerShape(999.dp))
            .padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (captionsVisible) borderColor.copy(alpha = 0.35f) else Color.Transparent)
                .semantics { contentDescription = captionDesc }
                .clickable(role = Role.Button, onClick = onToggleCaptions),
            contentAlignment = Alignment.Center
        ) {
            DsIcon(
                kind = DsIconKind.WrapText,
                contentDescription = null,
                size = 17.dp,
                tint = if (captionsVisible) primaryInk else secondaryInk
            )
        }

        Box(
            modifier = Modifier
                .width(1.dp)
                .height(15.dp)
                .background(borderColor)
        )

        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .semantics { contentDescription = pickerDesc }
                .clickable(role = Role.Button, onClick = onOpenVoiceOrSettings)
                .padding(horizontal = if (voiceName != null) 9.dp else 7.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (voiceName != null) {
                Text(
                    text = voiceName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = primaryInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                DsIcon(
                    kind = DsIconKind.Down,
                    contentDescription = null,
                    size = 13.dp,
                    tint = secondaryInk
                )
            } else {
                DsIcon(
                    kind = DsIconKind.Settings,
                    contentDescription = null,
                    size = 17.dp,
                    tint = primaryInk
                )
            }
        }
    }
}

@Composable
private fun VoiceQuickTextCapsule(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    containerColor: Color,
    borderColor: Color,
    primaryInk: Color,
    secondaryInk: Color,
    sendFill: Color,
    sendInk: Color,
    modifier: Modifier = Modifier
) {
    val hasText = value.isNotBlank()
    Row(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(containerColor)
            .border(AgclioDesign.borders.hairline, borderColor, RoundedCornerShape(999.dp))
            .padding(start = 16.dp, end = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            if (value.isEmpty()) {
                Text(
                    text = stringResource(R.string.voice_call_quick_text_placeholder),
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryInk.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = primaryInk),
                cursorBrush = SolidColor(primaryInk),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (hasText) {
            DsCircleIconButton(
                icon = DsRoundedIcons.Send,
                contentDescription = stringResource(R.string.voice_call_quick_text_send),
                onClick = onSend,
                size = 38.dp,
                iconSize = 17.dp,
                containerColor = sendFill,
                contentColor = sendInk,
                border = null
            )
        }
    }
}

@Composable
internal fun MinimizedVoiceBar(
    state: VoiceSessionState,
    activeVoiceName: String,
    onExpand: () -> Unit,
    onToggleMute: () -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val statusColor = when {
        state.phase == VoiceSessionPhase.ERROR -> AppColors.danger
        state.isReconnecting -> AppColors.warning
        state.isMuted -> MaterialTheme.colorScheme.onSurfaceVariant
        state.phase == VoiceSessionPhase.THINKING || state.phase == VoiceSessionPhase.CONNECTING -> AppColors.warning
        else -> MaterialTheme.colorScheme.primary
    }
    val phaseLabel = when {
        state.isReconnecting -> stringResource(R.string.voice_upgrade_reconnecting)
        state.isMuted && state.phase != VoiceSessionPhase.ERROR -> stringResource(R.string.voice_muted)
        else -> stringResource(voicePhaseLabelRes(state.phase))
    }
    val subtitle = activeVoiceName.takeIf { it.isNotBlank() }

    val miniVoiceShape = RoundedCornerShape(999.dp)
    Surface(
        onClick = onExpand,
        shape = miniVoiceShape,
        color = dsMaterialCardColor(MaterialTheme.colorScheme.surface).copy(alpha = 0.96f),
        border = dsFloatingControlBorder(),
        shadowElevation = 0.dp,
        modifier = modifier
            .dsFloatingControlElevation(shape = miniVoiceShape, isDark = isAppInDarkTheme())
            .dsSurfaceInnerRim(shape = miniVoiceShape, tier = DsSurfaceRimTier.FLOATING)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = phaseLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (state.phase != VoiceSessionPhase.ERROR) {
                DsCircleIconButton(
                    icon = if (state.isMuted) DsRoundedIcons.MicOff else DsRoundedIcons.Mic,
                    contentDescription = stringResource(
                        if (state.isMuted) R.string.voice_mode_unmute else R.string.voice_mode_mute
                    ),
                    onClick = onToggleMute,
                    size = 34.dp,
                    iconSize = 16.dp,
                    containerColor = if (state.isMuted) dsHighContrastFill() else dsMaterialCardColor(MaterialTheme.colorScheme.surfaceVariant),
                    contentColor = if (state.isMuted) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurface,
                    border = null
                )
            }
            DsCircleIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.voice_mode_end),
                onClick = onEnd,
                size = 34.dp,
                iconSize = 16.dp,
                containerColor = AppColors.danger,
                contentColor = Color.White,
                border = null
            )
        }
    }
}

@Composable
private fun VoicePickerSheet(
    voices: List<String>,
    selectedVoice: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cardFill = dsMaterialCardColor(MaterialTheme.colorScheme.surface)
    val itemFill = dsMaterialCardColor(MaterialTheme.colorScheme.surfaceVariant)

    Surface(
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = cardFill,
        border = BorderStroke(
            AgclioDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.voice_upgrade_pick_voice_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_close),
                    onClick = onDismiss,
                    size = 32.dp,
                    iconSize = 16.dp,
                    containerColor = itemFill,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    border = null
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                voices.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEach { voice ->
                            val isSelected = voice == selectedVoice
                            Surface(
                                onClick = { onSelect(voice) },
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else itemFill,
                                border = BorderStroke(
                                    if (isSelected) 1.5.dp else AgclioDesign.borders.hairline,
                                    if (isSelected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                ),
                                modifier = Modifier.weight(1f).semantics { selected = isSelected }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = voice,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (isSelected) {
                                        Spacer(Modifier.width(6.dp))
                                        DsIcon(
                                            kind = DsIconKind.Check,
                                            contentDescription = null,
                                            size = 16.dp,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

private fun voicePhaseLabelRes(phase: VoiceSessionPhase): Int = when (phase) {
    VoiceSessionPhase.CONNECTING -> R.string.voice_mode_connecting
    VoiceSessionPhase.LISTENING -> R.string.voice_mode_listening
    VoiceSessionPhase.THINKING -> R.string.voice_mode_thinking
    VoiceSessionPhase.SPEAKING -> R.string.voice_mode_speaking
    VoiceSessionPhase.INTERRUPTED -> R.string.voice_mode_interrupted
    VoiceSessionPhase.ERROR -> R.string.voice_error
    VoiceSessionPhase.IDLE -> R.string.voice_mode_title
}

@Composable
internal fun VoiceModelSetupGuideDialog(
    visible: Boolean,
    onOpenVoiceSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    if (!visible) return
    DsConfirmDialog(
        title = stringResource(R.string.voice_model_guide_title),
        message = stringResource(R.string.voice_model_guide_body),
        confirmLabel = stringResource(R.string.voice_model_guide_action),
        dismissLabel = stringResource(R.string.voice_model_guide_dismiss),
        onConfirm = onOpenVoiceSettings,
        onDismiss = onDismiss
    )
}
