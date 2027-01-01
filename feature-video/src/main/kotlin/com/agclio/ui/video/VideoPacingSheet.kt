package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.core.video.EditRequest
import com.agclio.core.video.EditStyle
import com.agclio.data.local.LocalVoiceInstallTarget
import com.agclio.data.local.LocalVoiceModelPhase
import com.agclio.data.local.LocalVoiceModelState
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import com.agclio.ui.designsystem.dsSoftSelectedFill

@Composable
internal fun VideoPacingSheet(
    request: EditRequest,
    primaryVolume: Float = 1f,
    primaryMuted: Boolean = false,
    hasSpeedCurve: Boolean = false,
    onSelectStyle: (EditStyle) -> Unit,
    onTogglePauses: (Boolean) -> Unit,
    onToggleFillers: (Boolean) -> Unit,
    onToggleRetakes: (Boolean) -> Unit,
    onTogglePunchIn: (Boolean) -> Unit,
    onSetPrimaryAudio: (volume: Float?, muted: Boolean?) -> Unit = { _, _ -> },
    onApplySpeedCurve: (preset: String?, intensity: Float) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_pacing_title), onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(EditStyle.TIGHT, stringResource(R.string.video_pacing_style_tight)),
                    DsSegmentOption(EditStyle.NATURAL, stringResource(R.string.video_pacing_style_natural)),
                    DsSegmentOption(EditStyle.PODCAST, stringResource(R.string.video_pacing_style_podcast)),
                ),
                selected = request.style,
                onSelect = onSelectStyle,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
            )

            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = stringResource(R.string.video_pacing_remove_pauses),
                    checked = request.removePauses,
                    onCheckedChange = onTogglePauses,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_pacing_remove_fillers),
                    checked = request.removeFillers,
                    onCheckedChange = onToggleFillers,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_pacing_remove_retakes),
                    checked = request.removeRetakes,
                    onCheckedChange = onToggleRetakes,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_pacing_punch_in),
                    checked = request.punchIn,
                    onCheckedChange = onTogglePunchIn,
                )
            }

            SpeedCurveAndAudioSection(
                primaryVolume = primaryVolume,
                primaryMuted = primaryMuted,
                hasSpeedCurve = hasSpeedCurve,
                onSetPrimaryAudio = onSetPrimaryAudio,
                onApplySpeedCurve = onApplySpeedCurve,
            )
        }
    }
}

@Composable
internal fun VideoAsrConfigSheet(
    localVoiceState: LocalVoiceModelState,
    initialEndpoint: String,
    initialApiKey: String,
    initialModel: String,
    initialPreferCloud: Boolean,
    onInstallLocalModel: () -> Unit,
    onCancelLocalInstall: () -> Unit,
    onSave: (endpoint: String, apiKey: String, model: String, preferCloud: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var endpoint by remember(initialEndpoint) { mutableStateOf(initialEndpoint) }
    var apiKey by remember(initialApiKey) { mutableStateOf(initialApiKey) }
    var model by remember(initialModel) { mutableStateOf(initialModel) }
    var preferCloud by remember(initialPreferCloud) { mutableStateOf(initialPreferCloud) }
    val isInstallingStt = localVoiceState.phase == LocalVoiceModelPhase.INSTALLING &&
        localVoiceState.activeTarget == LocalVoiceInstallTarget.STT
    val hasCloudFields = endpoint.isNotBlank() && apiKey.isNotBlank()

    DsSnapBottomSheet(
        onDismiss = onDismiss,
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_asr_title), onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSectionHeader(stringResource(R.string.video_asr_local_section))
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(AgclioDesign.spacing.md),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    when {
                        localVoiceState.hasModel -> {
                            Text(
                                text = stringResource(R.string.video_asr_local_ready_title),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.video_asr_local_ready_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        isInstallingStt -> {
                            val pct = (localVoiceState.progress ?: 0).coerceIn(0, 100) / 100f
                            DsProgress(
                                progress = pct,
                                label = localVoiceState.detail.ifBlank { stringResource(R.string.video_asr_downloading) },
                                showPercent = localVoiceState.progress != null,
                            )
                            DsButton(
                                text = stringResource(R.string.video_asr_cancel_download),
                                onClick = onCancelLocalInstall,
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        else -> {
                            Text(
                                text = stringResource(R.string.video_asr_not_installed_title),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.video_asr_not_installed_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (localVoiceState.phase == LocalVoiceModelPhase.ERROR &&
                                localVoiceState.activeTarget == LocalVoiceInstallTarget.STT &&
                                localVoiceState.detail.isNotBlank()
                            ) {
                                Text(
                                    text = localVoiceState.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            DsButton(
                                text = stringResource(R.string.video_asr_download_btn),
                                onClick = onInstallLocalModel,
                                kind = DsButtonKind.SECONDARY,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            DsSectionHeader(stringResource(R.string.video_asr_cloud_section))
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                BorderlessFormFieldRow(
                    label = stringResource(R.string.video_asr_endpoint_label),
                    value = endpoint,
                    placeholder = "https://api.openai.com/v1/audio/transcriptions",
                    onValueChange = { endpoint = it },
                )
                SheetRowDivider()
                BorderlessFormFieldRow(
                    label = stringResource(R.string.video_asr_api_key_label),
                    value = apiKey,
                    placeholder = "sk-...",
                    secret = true,
                    onValueChange = { apiKey = it },
                )
                SheetRowDivider()
                BorderlessFormFieldRow(
                    label = stringResource(R.string.video_asr_model_label),
                    value = model,
                    placeholder = "whisper-1",
                    onValueChange = { model = it },
                )
                if (hasCloudFields) {
                    SheetRowDivider()
                    UniformToggleRow(
                        title = stringResource(R.string.video_asr_prefer_cloud),
                        checked = preferCloud,
                        onCheckedChange = { preferCloud = it },
                    )
                }
            }
            DsButton(
                text = stringResource(R.string.video_asr_save_btn),
                onClick = { onSave(endpoint, apiKey, model, preferCloud) },
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun SheetHeader(
    title: String,
    onDone: (() -> Unit)?,
) {
    DsSheetHeader(
        title = title,
        showDefaultClose = onDone != null,
        modifier = Modifier.padding(
            start = AgclioDesign.spacing.screenHorizontal,
            end = AgclioDesign.spacing.screenHorizontal,
            bottom = AgclioDesign.spacing.sm,
        ),
    )
}

/**
 * Uniform-height 2-column option selector so sibling cards never stretch unevenly.
 */
@Composable
internal fun <T> UniformOptionGrid(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val rows = remember(options) { options.chunked(2) }
    val shape = DsSquircleShape(AgclioDesign.radii.md)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        rows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                row.forEach { (value, label) ->
                    val isSelected = value == selected
                    val interaction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                            .clip(shape)
                            .background(if (isSelected) dsSoftSelectedFill() else dsGroupedCardColor())
                            .dsRowPressHighlight()
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = { onSelect(value) },
                            )
                            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.md),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun UniformToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
            .dsRowPressHighlight()
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = { onCheckedChange(!checked) },
            )
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        DsSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
internal fun BorderlessFormFieldRow(
    label: String,
    value: String,
    placeholder: String,
    secret: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(modifier = Modifier.fillMaxWidth()) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun SheetRowDivider() {
    DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
}
