package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.mutableFloatStateOf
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
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AssetKind
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CropFitMode
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.CropRect
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.ColorGrade
import com.agclio.core.video.TransitionKind
import com.agclio.core.video.VisualEffectKind
import com.agclio.core.video.EditPlan
import com.agclio.core.video.EditRequest
import com.agclio.core.video.EditStyle
import com.agclio.core.video.PRIMARY_ASSET_ID
import com.agclio.core.video.ShortFormPreset
import com.agclio.core.video.StemApplyMode
import com.agclio.core.video.ShotCard
import com.agclio.core.video.ShotKind
import com.agclio.core.video.ShotSamplingMode
import com.agclio.core.video.Token
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.data.local.LocalVoiceInstallTarget
import com.agclio.data.local.LocalVoiceModelPhase
import com.agclio.data.local.LocalVoiceModelState
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import com.agclio.ui.designsystem.dsSoftSelectedFill

@Composable
internal fun VideoAspectSheet(
    selected: AspectRatio,
    cropPreset: CropPreset,
    cropFitMode: CropFitMode,
    cropRect: CropRect? = null,
    scale: Float = 1f,
    flipHorizontal: Boolean = false,
    flipVertical: Boolean = false,
    previewEngine: PreviewRenderEngine = PreviewRenderEngine.COMPOSITION_WYSIWYG,
    showSafeZone: Boolean,
    isAutoReframing: Boolean,
    onSelectAspect: (AspectRatio) -> Unit,
    onSelectCropPreset: (CropPreset) -> Unit,
    onSelectCropFitMode: (CropFitMode) -> Unit,
    onApplyCustomCrop: (CropRect?, Float) -> Unit = { _, _ -> },
    onToggleFlipHorizontal: (Boolean) -> Unit = {},
    onToggleFlipVertical: (Boolean) -> Unit = {},
    onSelectPreviewEngine: (PreviewRenderEngine) -> Unit = {},
    onRunAutoReframe: () -> Unit,
    onToggleSafeZone: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "构图与裁切", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSectionHeader("输出画幅")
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

            DsSectionHeader("画面裁切区域")
            UniformOptionGrid(
                options = listOf(
                    CropPreset.FULL to "全画幅",
                    CropPreset.CENTER_BAND to "仅取中间",
                    CropPreset.UPPER_SUBJECT to "上半主体",
                    CropPreset.LOWER_SUBJECT to "下半主体",
                ),
                selected = cropPreset,
                onSelect = onSelectCropPreset,
            )

            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(CropFitMode.FILL, "填满"),
                    DsSegmentOption(CropFitMode.BLUR_BG, "背景模糊"),
                    DsSegmentOption(CropFitMode.PAD_BLACK, "黑边"),
                ),
                selected = cropFitMode,
                onSelect = onSelectCropFitMode,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
            )

            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                        .dsRowPressHighlight()
                        .clickable(
                            enabled = !isAutoReframing,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onRunAutoReframe,
                        )
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "16:9 自动追踪裁切为 9:16",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "本地人脸与主体检测并生成平滑运镜关键帧",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isAutoReframing) {
                        DsBlockScanIndicator(
                            color = MaterialTheme.colorScheme.primary,
                            blockCount = 4,
                        )
                    } else {
                        Text(
                            text = "执行",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                SheetRowDivider()
                UniformToggleRow(
                    title = "画面左右镜像（前置自拍矫正）",
                    checked = flipHorizontal,
                    onCheckedChange = onToggleFlipHorizontal,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "画面上下翻转",
                    checked = flipVertical,
                    onCheckedChange = onToggleFlipVertical,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "安全区参考线",
                    checked = showSafeZone,
                    onCheckedChange = onToggleSafeZone,
                )
            }

            DsSectionHeader("预览渲染引擎")
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(PreviewRenderEngine.COMPOSITION_WYSIWYG, "同源硬件"),
                    DsSegmentOption(PreviewRenderEngine.EXOPLAYER_COMPAT, "轻量兼容"),
                ),
                selected = previewEngine,
                onSelect = onSelectPreviewEngine,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
            )

            FreeCropControlsSection(
                cropRect = cropRect,
                scale = scale,
                onApplyCustomCrop = onApplyCustomCrop,
            )
        }
    }
}

@Composable
internal fun VideoPackagingSheet(
    plan: EditPlan,
    request: EditRequest,
    onSelectShortFormPreset: (ShortFormPreset) -> Unit,
    onSelectCaptionPreset: (CaptionPreset) -> Unit,
    onToggleDucking: (Boolean) -> Unit,
    onToggleVoiceDenoise: (Boolean) -> Unit,
    onSetVoiceDenoiseStrength: (Float) -> Unit,
    isSpleeterInstalled: Boolean = false,
    isDownloadingSpleeter: Boolean = false,
    spleeterDownloadProgress: Int? = null,
    isSeparatingStems: Boolean = false,
    stemSeparationProgress: Float? = null,
    stemSeparationStatus: String? = null,
    onDownloadSpleeter: () -> Unit = {},
    onRemoveSpleeter: () -> Unit = {},
    onSeparateStems: (StemApplyMode) -> Unit = {},
    onClearOverlays: () -> Unit,
    onClearPipTracks: () -> Unit,
    onClearAudioTracks: () -> Unit,
    captionFontSummary: String = "默认样式 · 系统默认",
    onOpenCaptionFontSheet: () -> Unit = {},
    hasIntroCover: Boolean = false,
    onOpenCoverSheet: () -> Unit = {},
    onOpenStickerSheet: () -> Unit = {},
    onOpenBrollSheet: () -> Unit = {},
    onSelectVisualEffect: (VisualEffectKind?, Float) -> Unit = { _, _ -> },
    onSelectTransition: (TransitionKind, Int) -> Unit = { _, _ -> },
    onSelectColorGrade: (ColorGrade?) -> Unit = {},
    onDismiss: () -> Unit,
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "短视频包装", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSectionHeader("风格预设")
            UniformOptionGrid(
                options = listOf(
                    ShortFormPreset.NONE to "无预设",
                    ShortFormPreset.TALKING_HEAD to "口播精剪",
                    ShortFormPreset.FEED_AD to "信息流广告",
                    ShortFormPreset.COMMENTARY_MONTAGE to "文案混剪",
                ),
                selected = plan.shortFormPreset,
                onSelect = onSelectShortFormPreset,
            )

            DsSectionHeader("字幕样式")
            UniformOptionGrid(
                options = listOf(
                    CaptionPreset.CLEAN to "口播黑描边",
                    CaptionPreset.BOLD_CARD to "重点词高亮",
                    CaptionPreset.MINIMAL to "极简半透明",
                    CaptionPreset.OFF to "关闭字幕",
                ),
                selected = plan.captionPreset,
                onSelect = onSelectCaptionPreset,
            )
            DsButton(
                text = "自定义底色条与本地字体 · $captionFontSummary",
                onClick = onOpenCaptionFontSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = if (hasIntroCover) {
                    "视频封面制作 · 已写入首帧"
                } else {
                    "制作视频封面（抽帧 / 模板 / 写入首帧）"
                },
                onClick = onOpenCoverSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = "在线贴纸库（遮脸表情 / 花草云朵 / 人物）",
                onClick = onOpenStickerSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = "CC0 空镜库（B-roll 切镜 / 画中画）",
                onClick = onOpenBrollSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )

            val firstSeg = plan.keptSegments.firstOrNull()
            VisualEffectsSection(
                activeEffects = firstSeg?.effects.orEmpty(),
                onSelectEffect = onSelectVisualEffect,
            )

            TransitionsAndColorSection(
                activeTransition = firstSeg?.transitionIn?.kind ?: TransitionKind.NONE,
                activeTransitionMs = firstSeg?.transitionIn?.durationMs ?: 280,
                activeColorGrade = firstSeg?.colorGrade,
                onSelectTransition = onSelectTransition,
                onSelectColorGrade = onSelectColorGrade,
            )

            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = "人声说话时 BGM 自动闪避",
                    checked = request.ducking.enabled,
                    onCheckedChange = onToggleDucking,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "人声 AI 降噪（GTCRN 端侧）",
                    checked = request.voiceDenoise,
                    onCheckedChange = onToggleVoiceDenoise,
                )
                if (request.voiceDenoise) {
                    var draftStrength by remember(request.voiceDenoiseStrength) {
                        mutableFloatStateOf(request.voiceDenoiseStrength.coerceIn(0.2f, 1f))
                    }
                    LabeledSliderRow(
                        label = "降噪强度",
                        valueText = "${(draftStrength * 100f).toInt()}%",
                        value = draftStrength,
                        valueRange = 0.2f..1f,
                        onValueChange = { draftStrength = it },
                        onValueChangeFinished = { onSetVoiceDenoiseStrength(draftStrength) },
                    )
                }
                SheetRowDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "人声与背景音乐分离（Spleeter）",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stemSeparationStatus ?: if (isSpleeterInstalled) {
                                    "端侧模型已就绪 · 离线拆出纯人声与纯伴奏"
                                } else {
                                    "按需下载 FP16 模型（约 38 MB），不占安装包体积"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!isSpleeterInstalled) {
                            DsButton(
                                text = if (isDownloadingSpleeter) {
                                    "${spleeterDownloadProgress ?: 0}%"
                                } else {
                                    "下载模型"
                                },
                                onClick = onDownloadSpleeter,
                                enabled = !isDownloadingSpleeter,
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                            )
                        } else if (!isSeparatingStems) {
                            DsButton(
                                text = "删除模型",
                                onClick = onRemoveSpleeter,
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    }
                    if (isSpleeterInstalled) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            DsButton(
                                text = if (isSeparatingStems) {
                                    "分离中 ${((stemSeparationProgress ?: 0f) * 100f).toInt()}%"
                                } else {
                                    "只留纯人声"
                                },
                                onClick = { onSeparateStems(StemApplyMode.KEEP_VOCALS_ONLY) },
                                enabled = !isSeparatingStems,
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.weight(1f),
                            )
                            DsButton(
                                text = "只留纯伴奏",
                                onClick = { onSeparateStems(StemApplyMode.KEEP_BGM_ONLY) },
                                enabled = !isSeparatingStems,
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.weight(1f),
                            )
                            DsButton(
                                text = "拆成双轨",
                                onClick = { onSeparateStems(StemApplyMode.SPLIT_BOTH_TRACKS) },
                                enabled = !isSeparatingStems,
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                if (plan.overlays.isNotEmpty() || plan.pipTracks.isNotEmpty() || plan.audioTracks.isNotEmpty()) {
                    SheetRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "贴图 ${plan.overlays.size} · PiP ${plan.pipTracks.size} · 音轨 ${plan.audioTracks.size}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            if (plan.overlays.isNotEmpty()) {
                                DsButton(
                                    text = "清贴图",
                                    onClick = onClearOverlays,
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            if (plan.pipTracks.isNotEmpty()) {
                                DsButton(
                                    text = "清 PiP",
                                    onClick = onClearPipTracks,
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            if (plan.audioTracks.isNotEmpty()) {
                                DsButton(
                                    text = "清音轨",
                                    onClick = onClearAudioTracks,
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun VideoAssetsSheet(
    plan: EditPlan,
    isAddingAsset: Boolean,
    shotSamplingMode: ShotSamplingMode,
    isIndexingShots: Boolean,
    indexProgressLabel: String? = null,
    isSlicingExport: Boolean,
    shotCards: List<ShotCard>,
    contactSheetCount: Int,
    onSelectSamplingMode: (ShotSamplingMode) -> Unit,
    onIndexAssetPool: () -> Unit,
    onCancelIndexAssetPool: () -> Unit = {},
    onOpenOnlineVoiceover: () -> Unit = {},
    onOpenBuiltinSfx: () -> Unit = {},
    onOpenStickerSheet: () -> Unit = {},
    onOpenBrollSheet: () -> Unit = {},
    onOpenBgmLibrary: () -> Unit = {},
    onImportVoiceover: () -> Unit = {},
    onExportLosslessSlices: () -> Unit,
    onAddVideoAsset: () -> Unit,
    onAddAudioAsset: () -> Unit,
    onAddImageAsset: () -> Unit,
    onReplacePrimaryVideo: () -> Unit,
    onUpdateAudioTrack: (AudioTrackClip) -> Unit = {},
    onRemoveAudioTrack: (String) -> Unit = {},
    onUpdateOverlay: (OverlayItem) -> Unit = {},
    onRemoveOverlay: (String) -> Unit = {},
    onUpdatePipTrack: (PipTrackItem) -> Unit = {},
    onRemovePipTrack: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val secondaryAssets = remember(plan.assets) {
        plan.assets.filter { it.assetId != PRIMARY_ASSET_ID }
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "素材池", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsButton(
                text = "配音与直接录音（AI 配音 / 麦克风口播）",
                onClick = onOpenOnlineVoiceover,
                kind = DsButtonKind.PRIMARY,
                enabled = !isAddingAsset,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsButton(
                    text = "导入本地配音",
                    onClick = onImportVoiceover,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = "内置音效（18）",
                    onClick = onOpenBuiltinSfx,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsButton(
                    text = "我的 BGM 曲库",
                    onClick = onOpenBgmLibrary,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = "在线贴纸库（26）",
                    onClick = onOpenStickerSheet,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
            }
            DsButton(
                text = "CC0 空镜库（免费 B-roll / Pexels）",
                onClick = onOpenBrollSheet,
                kind = DsButtonKind.SECONDARY,
                size = DsButtonSize.COMPACT,
                enabled = !isAddingAsset,
                modifier = Modifier.fillMaxWidth(),
            )
            DsSectionHeader("导入辅助素材")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = "B-roll 视频",
                    onClick = onAddVideoAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = "BGM / 音效",
                    onClick = onAddAudioAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = "贴图 / 图片",
                    onClick = onAddImageAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }

            if (isAddingAsset) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                    Text(
                        text = "正在解析并加入素材池…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            MountedTracksInspectorSection(
                plan = plan,
                onUpdateAudioTrack = onUpdateAudioTrack,
                onRemoveAudioTrack = onRemoveAudioTrack,
                onUpdateOverlay = onUpdateOverlay,
                onRemoveOverlay = onRemoveOverlay,
                onUpdatePipTrack = onUpdatePipTrack,
                onRemovePipTrack = onRemovePipTrack,
            )

            if (secondaryAssets.isNotEmpty()) {
                DsSectionHeader("已挂载素材（${secondaryAssets.size}）")
                DsSettingsGroup(count = secondaryAssets.size) { index ->
                    val asset = secondaryAssets[index]
                    val kindLabel = when (asset.kind) {
                        AssetKind.VIDEO -> "视频"
                        AssetKind.AUDIO -> "音频"
                        AssetKind.IMAGE -> "图片"
                    }
                    val dur = if (asset.probe.durationMs > 0L) {
                        " · ${VideoStudioUiLogic.formatShortDuration(asset.probe.durationMs)}"
                    } else {
                        ""
                    }
                    DsSettingsRow(
                        title = asset.label?.takeIf { it.isNotBlank() } ?: asset.probe.fileName.ifBlank { asset.assetId },
                        subtitle = "${asset.assetId} · $kindLabel$dur",
                        onClick = {},
                        showChevron = false,
                    )
                }
            }

            DsSectionHeader("镜头识别与 3×3 拼图索引")
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(ShotSamplingMode.ECO, "省流"),
                    DsSegmentOption(ShotSamplingMode.AUTO, "自动"),
                    DsSegmentOption(ShotSamplingMode.FINE, "精细"),
                ),
                selected = shotSamplingMode,
                onSelect = onSelectSamplingMode,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )
            val modeDesc = when (shotSamplingMode) {
                ShotSamplingMode.ECO -> "长素材优先，降低抽帧密度，节省视觉 Token"
                ShotSamplingMode.AUTO -> "按时长动态抽帧，自动切分长镜头并剔除模糊帧"
                ShotSamplingMode.FINE -> "0.5 秒高密扫描，适合快切广告与动作卡点"
            }
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsRowPressHighlight()
                        .clickable(
                            enabled = !isIndexingShots,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onIndexAssetPool,
                        )
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = if (isIndexingShots) {
                                indexProgressLabel ?: "正在扫描镜头并合成拼图…"
                            } else {
                                "扫描并生成 3×3 镜头拼图"
                            },
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        val keepCount = remember(shotCards) {
                            shotCards.count { it.shotKind != ShotKind.DISCARD && it.keepForExport != false }
                        }
                        val filteredCount = (shotCards.size - keepCount).coerceAtLeast(0)
                        Text(
                            text = if (shotCards.isNotEmpty() || contactSheetCount > 0) {
                                val filterNote = if (filteredCount > 0) "（过滤 $filteredCount 段废片/重复）" else ""
                                "有效切片 $keepCount 个$filterNote · $contactSheetCount 张 3×3 拼图"
                            } else {
                                modeDesc
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isIndexingShots) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.primary,
                                blockCount = 4,
                            )
                            DsButton(
                                text = "取消",
                                onClick = onCancelIndexAssetPool,
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    } else {
                        Text(
                            text = "扫描",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                val exportableCount = remember(shotCards) {
                    shotCards.count { it.shotKind != ShotKind.DISCARD && it.keepForExport != false }
                }
                if (exportableCount > 0) {
                    SheetRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .dsRowPressHighlight()
                            .clickable(
                                enabled = !isSlicingExport && !isIndexingShots,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onExportLosslessSlices,
                            )
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = if (isSlicingExport) "正在零重编码切出素材…" else "无损批量切出独立素材",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "零画质损失导出 $exportableCount 个有效切片至相册 Movies/AgclioSlices",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isSlicingExport) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.primary,
                                blockCount = 4,
                            )
                        } else {
                            Text(
                                text = "切出",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            DsButton(
                text = "更换主视频",
                onClick = {
                    dismiss()
                    onReplacePrimaryVideo()
                },
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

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

private enum class AiEditExecutionMode {
    DIRECT,
    PROPOSE,
}

private data class QuotedTokenSpan(
    val startId: Int,
    val endId: Int,
    val tokenIds: List<Int>,
    val previewText: String,
)

private fun groupQuotedTokens(tokens: List<Token>): List<QuotedTokenSpan> {
    if (tokens.isEmpty()) return emptyList()
    val sorted = tokens.sortedBy { it.id }
    val spans = ArrayList<QuotedTokenSpan>()
    var group = mutableListOf(sorted.first())
    fun flush() {
        val text = group.joinToString("") { it.text }.trim().take(28)
        spans.add(
            QuotedTokenSpan(
                startId = group.first().id,
                endId = group.last().id,
                tokenIds = group.map { it.id },
                previewText = text,
            )
        )
    }
    for (i in 1 until sorted.size) {
        val tok = sorted[i]
        if (tok.id == group.last().id + 1) {
            group.add(tok)
        } else {
            flush()
            group = mutableListOf(tok)
        }
    }
    flush()
    return spans
}

private fun buildVideoAgentPrompt(
    planId: String,
    fileName: String,
    planVersion: Int,
    aspectRatioLabel: String,
    durationLabel: String,
    quotedSpans: List<QuotedTokenSpan>,
    mode: AiEditExecutionMode,
    userTask: String,
): String {
    val mediaSummary = buildString {
        append("planId=")
        append(planId)
        if (fileName.isNotBlank()) {
            append(" · 文件「")
            append(fileName)
            append("」")
        }
        append(" · v")
        append(planVersion)
        append(" · ")
        append(durationLabel)
        append(" · ")
        append(aspectRatioLabel)
    }
    val quoteBlock = if (quotedSpans.isNotEmpty()) {
        val rendered = quotedSpans.joinToString("；") { span ->
            val range = if (span.startId == span.endId) "#${span.startId}" else "#${span.startId}..#${span.endId}"
            "$range「${span.previewText}」"
        }
        "\n重点引用片段：$rendered"
    } else {
        ""
    }
    val modeDirective = when (mode) {
        AiEditExecutionMode.DIRECT -> "请通过 agclio-video 直接执行修改，完成后简洁汇报新版本号与前后时长/片段变化。"
        AiEditExecutionMode.PROPOSE -> "请先读取当前状态与文稿并给出剪辑方案和预期改动，等我确认后再调用 video_plan 修改。"
    }
    return "请使用 video-edit 工作流处理当前视频工程（$mediaSummary）。$quoteBlock\n需求：$userTask\n$modeDirective"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VideoAiEditSheet(
    planId: String,
    fileName: String,
    planVersion: Int,
    aspectRatioLabel: String,
    durationLabel: String,
    savedLabel: String,
    hasTranscript: Boolean,
    quotedTokens: List<Token>,
    onRemoveQuotedToken: (Int) -> Unit,
    onClearQuotedTokens: () -> Unit,
    onSubmitInstruction: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var instruction by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(AiEditExecutionMode.DIRECT) }
    val quotedSpans = remember(quotedTokens) { groupQuotedTokens(quotedTokens) }
    val presets = remember(hasTranscript) {
        if (hasTranscript) {
            listOf(
                "紧凑口播 · 去口癖与长停顿" to "做紧凑口播精剪：先查看 video_inspect 和 video_transcript，再应用 style=tight，去除口癖、重录废句和长停顿并开启轻推镜。",
                "信息流广告 · 节奏包装与贴图" to "按信息流广告预设包装：应用 shortFormPreset=feed_ad、9:16 竖屏、重点词高亮字幕，并在核心卖点词锚定贴图与闪白转场。",
                "按口播文稿生成分镜表" to "先扫描素材池镜头卡，再按口播文稿逐句生成可审核分镜表（video_storyboard set_sheet），等我在分镜页确认后再编译版本。",
                "16:9 转 9:16 自动主体追踪" to "把当前横屏素材用 16:9→9:16 自动追踪裁切并平滑关键帧运镜，同时开启安全区与口播字幕。",
                "仅删重录废句 · 保留自然气口" to "先读取 video_transcript，只帮我删除重录废句和明显卡壳，保留自然停顿气口，不要强行压缩节奏。",
                "自动精剪并准备 1080p 导出" to "按标准流程完成精剪（去口癖、重录、长停顿，开启清晰字幕），生成新版本后告诉我节省了多少时长，确认无误再触发 1080p 导出。",
            )
        } else {
            listOf(
                "切掉静音停顿 · 紧凑节奏" to "当前工程无逐词文稿，请查看 video_inspect 后应用 style=tight 并开启去停顿与轻推镜，尽量压缩静音空档。",
                "9:16 竖屏 · 轻推镜" to "把画幅改为 9:16 竖屏，保持自然节奏并开启轻推镜，关闭字幕避免空占位。",
                "16:9 横屏 · 自然节奏" to "把画幅改为 16:9 横屏，应用 natural 自然节奏并保留平滑过渡。",
                "检查方案并准备 1080p 导出" to "检查当前剪辑方案与保留片段，汇报总时长与剪除静音占比，无问题再触发 1080p 导出。",
            )
        }
    }
    val subtitleText = "v$planVersion · $durationLabel · $aspectRatioLabel" +
        if (savedLabel.isNotBlank()) "（已省 $savedLabel）" else ""

    DsBottomSheet(
        onDismiss = onDismiss,
        title = "智能剪辑",
        subtitle = subtitleText,
        skipPartiallyExpanded = true,
    ) {
        DsSheetScrollColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(AiEditExecutionMode.DIRECT, "直接剪辑"),
                    DsSegmentOption(AiEditExecutionMode.PROPOSE, "先给方案"),
                ),
                selected = mode,
                onSelect = { mode = it },
                size = DsSlidingSelectorSize.Slim,
                modifier = Modifier.fillMaxWidth(),
            )

            if (quotedSpans.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsSectionHeader("已引用片段（${quotedTokens.size} 词）")
                        DsButton(
                            text = "清空",
                            onClick = onClearQuotedTokens,
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        quotedSpans.forEach { span ->
                            val rangeLabel = if (span.startId == span.endId) {
                                "#${span.startId}"
                            } else {
                                "#${span.startId}..#${span.endId}"
                            }
                            Box(
                                modifier = Modifier
                                    .clip(DsSquircleShape(AgclioDesign.radii.sm))
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f))
                                    .clickable {
                                        span.tokenIds.forEach(onRemoveQuotedToken)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "$rangeLabel 「${span.previewText}」 ×",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                DsSectionHeader("快捷指令")
                DsSettingsGroup(count = presets.size) { index ->
                    val (title, task) = presets[index]
                    DsSettingsRow(
                        title = title,
                        onClick = {
                            onSubmitInstruction(
                                buildVideoAgentPrompt(
                                    planId = planId,
                                    fileName = fileName,
                                    planVersion = planVersion,
                                    aspectRatioLabel = aspectRatioLabel,
                                    durationLabel = durationLabel,
                                    quotedSpans = quotedSpans,
                                    mode = mode,
                                    userTask = task,
                                )
                            )
                        },
                        showChevron = true,
                    )
                }
            }

            DsTextField(
                value = instruction,
                onValueChange = { instruction = it },
                label = "自定义剪辑要求",
                placeholder = if (quotedSpans.isNotEmpty()) {
                    "例如：删掉上面引用的片段，或把这段里的口误替掉…"
                } else {
                    "例如：删掉开头卡壳、把「阿克里奥」改成 Agclio、输出 9:16 竖屏…"
                },
                singleLine = false,
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )

            DsButton(
                text = if (mode == AiEditExecutionMode.DIRECT) "交给智能体剪辑" else "让智能体先给方案",
                onClick = {
                    val trimmed = instruction.trim()
                    val task = trimmed.ifEmpty { presets.first().second }
                    onSubmitInstruction(
                        buildVideoAgentPrompt(
                            planId = planId,
                            fileName = fileName,
                            planVersion = planVersion,
                            aspectRatioLabel = aspectRatioLabel,
                            durationLabel = durationLabel,
                            quotedSpans = quotedSpans,
                            mode = mode,
                            userTask = task,
                        )
                    )
                },
                kind = DsButtonKind.PRIMARY,
                size = DsButtonSize.STANDARD,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
