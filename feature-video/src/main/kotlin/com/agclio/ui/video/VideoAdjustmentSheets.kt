package com.agclio.ui.video

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.ColorGrade
import com.agclio.core.video.CropFitMode
import com.agclio.core.video.CropRect
import com.agclio.core.video.EditPlan
import com.agclio.core.video.EditRequest
import com.agclio.core.video.ShortFormPreset
import com.agclio.core.video.StemApplyMode
import com.agclio.core.video.TransitionKind
import com.agclio.core.video.VisualEffectKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight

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
                text = "空镜库（B-roll 切镜 / 画中画）",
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
