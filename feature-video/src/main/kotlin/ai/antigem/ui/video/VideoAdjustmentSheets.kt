package ai.antigem.ui.video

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
import androidx.compose.material3.HorizontalDivider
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
import ai.antigem.core.video.AspectRatio
import ai.antigem.core.video.CaptionPreset
import ai.antigem.core.video.EditRequest
import ai.antigem.core.video.EditStyle
import ai.antigem.core.video.Media3VideoEngine
import ai.antigem.data.local.LocalVoiceInstallTarget
import ai.antigem.data.local.LocalVoiceModelPhase
import ai.antigem.data.local.LocalVoiceModelState
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSheetHeightPolicy
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSnapBottomSheet
import ai.antigem.ui.designsystem.DsSquircleShape
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsRowPressHighlight
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import java.io.File

@Composable
internal fun VideoAspectSheet(
    selected: AspectRatio,
    showSafeZone: Boolean,
    onSelectAspect: (AspectRatio) -> Unit,
    onToggleSafeZone: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "画幅", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            UniformOptionGrid(
                options = listOf(
                    AspectRatio.PORTRAIT_9X16 to "9:16 竖屏",
                    AspectRatio.LANDSCAPE_16X9 to "16:9 横屏",
                    AspectRatio.SQUARE_1X1 to "1:1 方形",
                    AspectRatio.ORIGINAL to "原画幅",
                ),
                selected = selected,
                onSelect = onSelectAspect,
            )
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = "安全区参考线",
                    checked = showSafeZone,
                    onCheckedChange = onToggleSafeZone,
                )
            }
        }
    }
}

@Composable
internal fun VideoCaptionSheet(
    selected: CaptionPreset,
    onSelectPreset: (CaptionPreset) -> Unit,
    onDismiss: () -> Unit,
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "字幕", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            UniformOptionGrid(
                options = listOf(
                    CaptionPreset.CLEAN to "口播黑描边",
                    CaptionPreset.BOLD_CARD to "重点词高亮",
                    CaptionPreset.MINIMAL to "极简半透明",
                    CaptionPreset.OFF to "关闭字幕",
                ),
                selected = selected,
                onSelect = onSelectPreset,
            )
        }
    }
}

@Composable
internal fun VideoPacingSheet(
    request: EditRequest,
    onSelectStyle: (EditStyle) -> Unit,
    onTogglePauses: (Boolean) -> Unit,
    onToggleFillers: (Boolean) -> Unit,
    onToggleRetakes: (Boolean) -> Unit,
    onTogglePunchIn: (Boolean) -> Unit,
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
        }
    }
}

@Composable
internal fun VideoExportSheet(
    resolution: Media3VideoEngine.ExportResolution,
    includeSrt: Boolean,
    exportState: Media3VideoEngine.ExportState?,
    savedMessage: String?,
    onResolutionChange: (Media3VideoEngine.ExportResolution) -> Unit,
    onIncludeSrtChange: (Boolean) -> Unit,
    onStartExport: () -> Unit,
    onSaveToGallery: (File) -> Unit,
    onShareFile: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    val isExporting = exportState is Media3VideoEngine.ExportState.Preparing ||
        exportState is Media3VideoEngine.ExportState.Progress

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        dismissible = !isExporting,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "导出", onDone = if (isExporting) null else dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(Media3VideoEngine.ExportResolution.P1080, "1080p 高清"),
                    DsSegmentOption(Media3VideoEngine.ExportResolution.P720, "720p 轻量"),
                ),
                selected = resolution,
                onSelect = onResolutionChange,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
            )

            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = "同步导出 SRT 字幕",
                    checked = includeSrt,
                    onCheckedChange = onIncludeSrtChange,
                )
            }

            when (exportState) {
                is Media3VideoEngine.ExportState.Preparing -> {
                    DsProgress(
                        progress = 0.05f,
                        label = "正在准备硬件管线…",
                        showPercent = true,
                    )
                }
                is Media3VideoEngine.ExportState.Progress -> {
                    DsProgress(
                        progress = exportState.fraction,
                        label = "正在硬件编码导出…",
                        showPercent = true,
                    )
                }
                is Media3VideoEngine.ExportState.Completed -> {
                    DsProgress(
                        progress = 1f,
                        label = "导出完成",
                        tone = DsStatusTone.SUCCESS,
                        showPercent = true,
                    )
                    if (!savedMessage.isNullOrBlank()) {
                        Text(
                            text = savedMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsButton(
                            text = "保存到相册",
                            onClick = { onSaveToGallery(exportState.outputFile) },
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                        )
                        DsButton(
                            text = "分享视频",
                            onClick = { onShareFile(exportState.outputFile) },
                            kind = DsButtonKind.PRIMARY,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is Media3VideoEngine.ExportState.Failed -> {
                    Text(
                        text = exportState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    DsButton(
                        text = "重试导出",
                        onClick = onStartExport,
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                null -> {
                    DsButton(
                        text = "开始导出",
                        onClick = onStartExport,
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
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
private fun SheetHeader(
    title: String,
    onDone: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.sheetHeaderMinHeight)
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (onDone != null) {
            DsButton(
                text = "完成",
                onClick = onDone,
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
            )
        }
    }
}

/**
 * Uniform-height 2-column option selector so sibling cards never stretch unevenly.
 */
@Composable
private fun <T> UniformOptionGrid(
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
private fun UniformToggleRow(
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
private fun BorderlessFormFieldRow(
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
private fun SheetRowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = AgclioDesign.spacing.lg),
        thickness = AgclioDesign.borders.hairline,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
    )
}
