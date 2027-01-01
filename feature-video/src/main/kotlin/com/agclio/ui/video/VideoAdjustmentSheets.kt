package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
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
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_adjust_aspect_title), onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSectionHeader(stringResource(R.string.video_adjust_output_aspect))
            UniformOptionGrid(
                options = listOf(
                    AspectRatio.PORTRAIT_9X16 to stringResource(R.string.video_adjust_aspect_9x16),
                    AspectRatio.LANDSCAPE_16X9 to stringResource(R.string.video_adjust_aspect_16x9),
                    AspectRatio.SQUARE_1X1 to stringResource(R.string.video_adjust_aspect_1x1),
                    AspectRatio.ORIGINAL to stringResource(R.string.video_adjust_aspect_original),
                ),
                selected = selected,
                onSelect = onSelectAspect,
            )

            DsSectionHeader(stringResource(R.string.video_adjust_crop_region))
            UniformOptionGrid(
                options = listOf(
                    CropPreset.FULL to stringResource(R.string.video_adjust_crop_full),
                    CropPreset.CENTER_BAND to stringResource(R.string.video_adjust_crop_center),
                    CropPreset.UPPER_SUBJECT to stringResource(R.string.video_adjust_crop_upper),
                    CropPreset.LOWER_SUBJECT to stringResource(R.string.video_adjust_crop_lower),
                ),
                selected = cropPreset,
                onSelect = onSelectCropPreset,
            )

            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(CropFitMode.FILL, stringResource(R.string.video_adjust_fit_fill)),
                    DsSegmentOption(CropFitMode.BLUR_BG, stringResource(R.string.video_adjust_fit_blur_bg)),
                    DsSegmentOption(CropFitMode.PAD_BLACK, stringResource(R.string.video_adjust_fit_pad_black)),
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
                            text = stringResource(R.string.video_adjust_auto_reframe_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.video_adjust_auto_reframe_subtitle),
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
                            text = stringResource(R.string.video_adjust_run),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_adjust_mirror_horizontal),
                    checked = flipHorizontal,
                    onCheckedChange = onToggleFlipHorizontal,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_adjust_flip_vertical),
                    checked = flipVertical,
                    onCheckedChange = onToggleFlipVertical,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_adjust_safe_zone_guides),
                    checked = showSafeZone,
                    onCheckedChange = onToggleSafeZone,
                )
            }

            DsSectionHeader(stringResource(R.string.video_adjust_preview_engine))
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(PreviewRenderEngine.COMPOSITION_WYSIWYG, stringResource(R.string.video_adjust_engine_wysiwyg)),
                    DsSegmentOption(PreviewRenderEngine.EXOPLAYER_COMPAT, stringResource(R.string.video_adjust_engine_compat)),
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
    captionFontSummary: String = stringResource(R.string.video_adjust_caption_font_default),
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
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_adjust_packaging_title), onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSectionHeader(stringResource(R.string.video_adjust_style_preset))
            UniformOptionGrid(
                options = listOf(
                    ShortFormPreset.NONE to stringResource(R.string.video_adjust_preset_none),
                    ShortFormPreset.TALKING_HEAD to stringResource(R.string.video_adjust_preset_talking_head),
                    ShortFormPreset.FEED_AD to stringResource(R.string.video_adjust_preset_feed_ad),
                    ShortFormPreset.COMMENTARY_MONTAGE to stringResource(R.string.video_adjust_preset_montage),
                ),
                selected = plan.shortFormPreset,
                onSelect = onSelectShortFormPreset,
            )

            DsSectionHeader(stringResource(R.string.video_adjust_caption_style))
            UniformOptionGrid(
                options = listOf(
                    CaptionPreset.CLEAN to stringResource(R.string.video_adjust_caption_clean),
                    CaptionPreset.BOLD_CARD to stringResource(R.string.video_adjust_caption_bold_card),
                    CaptionPreset.MINIMAL to stringResource(R.string.video_adjust_caption_minimal),
                    CaptionPreset.OFF to stringResource(R.string.video_adjust_caption_off),
                ),
                selected = plan.captionPreset,
                onSelect = onSelectCaptionPreset,
            )
            DsButton(
                text = stringResource(R.string.video_adjust_custom_bg_font, captionFontSummary),
                onClick = onOpenCaptionFontSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = if (hasIntroCover) {
                    stringResource(R.string.video_adjust_cover_embedded)
                } else {
                    stringResource(R.string.video_adjust_cover_create)
                },
                onClick = onOpenCoverSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = stringResource(R.string.video_adjust_stickers_entry),
                onClick = onOpenStickerSheet,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = stringResource(R.string.video_adjust_broll_entry),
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
                    title = stringResource(R.string.video_adjust_bgm_ducking),
                    checked = request.ducking.enabled,
                    onCheckedChange = onToggleDucking,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_adjust_vocal_denoise),
                    checked = request.voiceDenoise,
                    onCheckedChange = onToggleVoiceDenoise,
                )
                if (request.voiceDenoise) {
                    var draftStrength by remember(request.voiceDenoiseStrength) {
                        mutableFloatStateOf(request.voiceDenoiseStrength.coerceIn(0.2f, 1f))
                    }
                    LabeledSliderRow(
                        label = stringResource(R.string.video_adjust_denoise_strength),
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
                                text = stringResource(R.string.video_adjust_stem_sep_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stemSeparationStatus ?: if (isSpleeterInstalled) {
                                    stringResource(R.string.video_adjust_stem_sep_ready)
                                } else {
                                    stringResource(R.string.video_adjust_stem_sep_download_hint)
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
                                    stringResource(R.string.video_adjust_download_model)
                                },
                                onClick = onDownloadSpleeter,
                                enabled = !isDownloadingSpleeter,
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                            )
                        } else if (!isSeparatingStems) {
                            DsButton(
                                text = stringResource(R.string.video_adjust_delete_model),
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
                                    stringResource(R.string.video_adjust_separating_pct, ((stemSeparationProgress ?: 0f) * 100f).toInt())
                                } else {
                                    stringResource(R.string.video_adjust_vocals_only)
                                },
                                onClick = { onSeparateStems(StemApplyMode.KEEP_VOCALS_ONLY) },
                                enabled = !isSeparatingStems,
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.weight(1f),
                            )
                            DsButton(
                                text = stringResource(R.string.video_adjust_accompaniment_only),
                                onClick = { onSeparateStems(StemApplyMode.KEEP_BGM_ONLY) },
                                enabled = !isSeparatingStems,
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.weight(1f),
                            )
                            DsButton(
                                text = stringResource(R.string.video_adjust_split_dual_track),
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
                            text = stringResource(R.string.video_adjust_layers_summary, plan.overlays.size, plan.pipTracks.size, plan.audioTracks.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            if (plan.overlays.isNotEmpty()) {
                                DsButton(
                                    text = stringResource(R.string.video_adjust_clear_overlays),
                                    onClick = onClearOverlays,
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            if (plan.pipTracks.isNotEmpty()) {
                                DsButton(
                                    text = stringResource(R.string.video_adjust_clear_pip),
                                    onClick = onClearPipTracks,
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            if (plan.audioTracks.isNotEmpty()) {
                                DsButton(
                                    text = stringResource(R.string.video_adjust_clear_audio),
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
