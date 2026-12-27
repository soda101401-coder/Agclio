package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.core.resources.R
import ai.antigem.core.voice.VoiceSessionPhase
import ai.antigem.core.voice.VoiceSessionState
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIcon
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight

@Composable
internal fun VoiceTopActionCapsule(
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

    val capsuleShape = RoundedCornerShape(999.dp)
    Row(
        modifier = Modifier
            .height(42.dp)
            .dsFloatingControlElevation(shape = capsuleShape, isDark = isAppInDarkTheme())
            .clip(capsuleShape)
            .background(containerColor)
            .dsSurfaceInnerRim(shape = capsuleShape, tier = DsSurfaceRimTier.FLOATING)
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
internal fun VoiceQuickTextCapsule(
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
    val inputLabel = stringResource(R.string.voice_call_quick_text_placeholder)
    val quickCapsuleShape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .height(54.dp)
            .dsFloatingControlElevation(shape = quickCapsuleShape, isDark = isAppInDarkTheme())
            .clip(quickCapsuleShape)
            .background(containerColor)
            .dsSurfaceInnerRim(shape = quickCapsuleShape, tier = DsSurfaceRimTier.FLOATING)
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
                    text = inputLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryInk.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { hideFromAccessibility() }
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
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = inputLabel }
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
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        border = null,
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
                    containerColor = if (state.isMuted) dsHighContrastFill() else MaterialTheme.colorScheme.surfaceVariant,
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
                contentColor = MaterialTheme.colorScheme.onError,
                border = null
            )
        }
    }
}

@Composable
internal fun VoicePickerSheet(
    voices: List<String>,
    selectedVoice: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    previewingVoice: String? = null,
    onPreview: ((String) -> Unit)? = null,
) {
    val itemFill = MaterialTheme.colorScheme.surfaceVariant
    val voiceItemShape = RoundedCornerShape(14.dp)

    DsBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DsSheetHeader(
                title = stringResource(R.string.voice_upgrade_pick_voice_title),
                actions = {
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
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                voices.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEach { voice ->
                            val isSelected = voice == selectedVoice
                            Surface(
                                onClick = { onSelect(voice) },
                                shape = voiceItemShape,
                                color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else itemFill,
                                border = null,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .dsElasticPress(highlightShape = voiceItemShape)
                                    .dsSurfaceInnerRim(shape = voiceItemShape, tier = DsSurfaceRimTier.TACTILE)
                                    .semantics { selected = isSelected }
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
                                    if (onPreview != null) {
                                        DsCircleIconButton(
                                            icon = if (previewingVoice == voice) DsRoundedIcons.Pause else DsRoundedIcons.Play,
                                            contentDescription = stringResource(R.string.voice_upgrade_preview_voice, voice),
                                            onClick = { onPreview(voice) },
                                            size = 30.dp,
                                            iconSize = 16.dp,
                                            containerColor = Color.Transparent,
                                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            border = null
                                        )
                                    }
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

internal fun voicePhaseLabelRes(phase: VoiceSessionPhase): Int = when (phase) {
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
