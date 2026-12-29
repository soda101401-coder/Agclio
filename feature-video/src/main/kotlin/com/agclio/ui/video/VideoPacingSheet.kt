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
import androidx.compose.ui.unit.dp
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
import com.agclio.ui.designsystem.DsSheetHeightPolicy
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
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "节奏声音", onDone = dismiss)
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
                    DsSegmentOption(EditStyle.TIGHT, "紧凑"),
                    DsSegmentOption(EditStyle.NATURAL, "自然"),
                    DsSegmentOption(EditStyle.PODCAST, "播客"),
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
                    title = "自动删停顿",
                    checked = request.removePauses,
                    onCheckedChange = onTogglePauses,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "去除口癖",
                    checked = request.removeFillers,
                    onCheckedChange = onToggleFillers,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "去除重录",
                    checked = request.removeRetakes,
                    onCheckedChange = onToggleRetakes,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "景别推近",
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
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "语音转写设置", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSectionHeader("本地离线模型（默认）")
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
                                text = "SenseVoice 离线模型已就绪",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "与语音输入共用同一本地模型，导入视频时自动生成逐词时间轴。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        isInstallingStt -> {
                            val pct = (localVoiceState.progress ?: 0).coerceIn(0, 100) / 100f
                            DsProgress(
                                progress = pct,
                                label = localVoiceState.detail.ifBlank { "正在下载 SenseVoice 模型…" },
                                showPercent = localVoiceState.progress != null,
                            )
                            DsButton(
                                text = "取消下载",
                                onClick = onCancelLocalInstall,
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        else -> {
                            Text(
                                text = "尚未下载本地模型",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "约 228 MB，下载后支持完全离线识别，无需配置云端 API Key。",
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
                                text = "下载离线模型",
                                onClick = onInstallLocalModel,
                                kind = DsButtonKind.SECONDARY,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            DsSectionHeader("云端 Whisper 接口（可选）")
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                BorderlessFormFieldRow(
                    label = "接口地址",
                    value = endpoint,
                    placeholder = "https://api.openai.com/v1/audio/transcriptions",
                    onValueChange = { endpoint = it },
                )
                SheetRowDivider()
                BorderlessFormFieldRow(
                    label = "API Key",
                    value = apiKey,
                    placeholder = "sk-...",
                    secret = true,
                    onValueChange = { apiKey = it },
                )
                SheetRowDivider()
                BorderlessFormFieldRow(
                    label = "模型名称",
                    value = model,
                    placeholder = "whisper-1",
                    onValueChange = { model = it },
                )
                if (hasCloudFields) {
                    SheetRowDivider()
                    UniformToggleRow(
                        title = "优先使用云端转写",
                        checked = preferCloud,
                        onCheckedChange = { preferCloud = it },
                    )
                }
            }
            DsButton(
                text = "保存设置",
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
        verticalArrangement = Arrangement.spacedBy(4.dp),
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
