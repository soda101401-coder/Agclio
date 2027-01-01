package com.agclio.ui.video

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.AudioTrackRole
import com.agclio.core.video.CropRect
import com.agclio.core.video.EditPlan
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.OverlayKind
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.VisualEffectKind
import com.agclio.core.video.ColorGrade
import com.agclio.core.video.TransitionKind
import com.agclio.core.video.VisualEffectSpec
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSlider
import com.agclio.ui.designsystem.dsGroupedCardColor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

private val VISUAL_EFFECT_OPTIONS: List<Pair<VisualEffectKind?, Int>> = listOf(
    null to R.string.video_fx_none,
    VisualEffectKind.GLITCH to R.string.video_fx_glitch,
    VisualEffectKind.CHROMATIC to R.string.video_fx_chromatic,
    VisualEffectKind.FILM_GRAIN to R.string.video_fx_film_grain,
    VisualEffectKind.BLOOM to R.string.video_fx_bloom,
    VisualEffectKind.VHS to R.string.video_fx_vhs,
    VisualEffectKind.RADIAL_BLUR to R.string.video_fx_radial_blur,
    VisualEffectKind.FLASH_BLACK to R.string.video_fx_flash_black,
    VisualEffectKind.RETRO_WARM to R.string.video_fx_retro_warm,
    VisualEffectKind.NEON_EDGE to R.string.video_fx_neon_edge,
    VisualEffectKind.PIXELATE to R.string.video_fx_pixelate,
    VisualEffectKind.HEARTBEAT to R.string.video_fx_heartbeat,
    VisualEffectKind.MICRO_SHAKE to R.string.video_fx_micro_shake,
    VisualEffectKind.ZOOM_PUNCH to R.string.video_fx_zoom_punch,
    VisualEffectKind.SHAKE to R.string.video_fx_shake,
    VisualEffectKind.VIGNETTE to R.string.video_fx_vignette,
)

@Composable
internal fun VisualEffectsSection(
    activeEffects: List<VisualEffectSpec>,
    onSelectEffect: (VisualEffectKind?, Float) -> Unit,
) {
    val active = activeEffects.firstOrNull()
    var draftIntensity by remember(active?.kind, active?.intensity) {
        mutableFloatStateOf((active?.intensity ?: 0.6f).coerceIn(0.1f, 1f))
    }

    DsSectionHeader(stringResource(R.string.video_fx_section_header))
    UniformOptionGrid(
        options = VISUAL_EFFECT_OPTIONS.map { (k, resId) -> k to stringResource(resId) },
        selected = active?.kind,
        onSelect = { kind ->
            onSelectEffect(kind, draftIntensity)
        },
    )
    if (active != null) {
        DsCard(
            containerColor = dsGroupedCardColor(),
            contentPadding = PaddingValues(0.dp),
        ) {
            LabeledSliderRow(
                label = stringResource(R.string.video_fx_intensity),
                valueText = "${(draftIntensity * 100f).roundToInt()}%",
                value = draftIntensity,
                valueRange = 0.1f..1f,
                onValueChange = { draftIntensity = it },
                onValueChangeFinished = { onSelectEffect(active.kind, draftIntensity) },
            )
        }
    }
}

private val TRANSITION_OPTIONS: List<Pair<TransitionKind, Int>> = listOf(
    TransitionKind.NONE to R.string.video_trans_none,
    TransitionKind.FADE_BLACK to R.string.video_trans_fade_black,
    TransitionKind.FLASH_WHITE to R.string.video_trans_flash_white,
    TransitionKind.ZOOM_IN to R.string.video_trans_zoom_in,
    TransitionKind.ZOOM_OUT to R.string.video_trans_zoom_out,
    TransitionKind.SLIDE_LEFT to R.string.video_trans_slide_left,
    TransitionKind.SLIDE_RIGHT to R.string.video_trans_slide_right,
    TransitionKind.SLIDE_UP to R.string.video_trans_slide_up,
    TransitionKind.WIPE_LEFT to R.string.video_trans_wipe_left,
    TransitionKind.CIRCLE_IRIS to R.string.video_trans_circle_iris,
    TransitionKind.BLUR_DISSOLVE to R.string.video_trans_blur_dissolve,
    TransitionKind.GLITCH_CUT to R.string.video_trans_glitch_cut,
    TransitionKind.SPIN_BLUR to R.string.video_trans_spin_blur,
)

private val COLOR_PRESET_OPTIONS: List<Pair<String?, Int>> = listOf(
    null to R.string.video_color_original,
    "cinematic" to R.string.video_color_cinematic,
    "film_kodak" to R.string.video_color_film_kodak,
    "fuji_clean" to R.string.video_color_fuji_clean,
    "golden_hour" to R.string.video_color_golden_hour,
    "warm" to R.string.video_color_warm,
    "cool" to R.string.video_color_cool,
    "vivid" to R.string.video_color_vivid,
    "cyber_neon" to R.string.video_color_cyber_neon,
    "matte_fade" to R.string.video_color_matte_fade,
    "bw" to R.string.video_color_bw,
)

@Composable
internal fun TransitionsAndColorSection(
    activeTransition: TransitionKind,
    activeTransitionMs: Int,
    activeColorGrade: ColorGrade?,
    onSelectTransition: (TransitionKind, Int) -> Unit,
    onSelectColorGrade: (ColorGrade?) -> Unit,
) {
    var draftTransMs by remember(activeTransition, activeTransitionMs) {
        mutableFloatStateOf(activeTransitionMs.coerceIn(120, 800).toFloat())
    }
    val grade = activeColorGrade ?: ColorGrade()
    var draftBrightness by remember(grade.brightness) { mutableFloatStateOf(grade.brightness.coerceIn(-0.5f, 0.5f)) }
    var draftContrast by remember(grade.contrast) { mutableFloatStateOf(grade.contrast.coerceIn(-0.5f, 0.5f)) }
    var draftSaturation by remember(grade.saturation) { mutableFloatStateOf(grade.saturation.coerceIn(-1f, 1f)) }
    var draftTemp by remember(grade.temperature) { mutableFloatStateOf(grade.temperature.coerceIn(-1f, 1f)) }
    var draftHighlights by remember(grade.highlights) { mutableFloatStateOf(grade.highlights.coerceIn(-1f, 1f)) }
    var draftShadows by remember(grade.shadows) { mutableFloatStateOf(grade.shadows.coerceIn(-1f, 1f)) }
    var draftSharpen by remember(grade.sharpen) { mutableFloatStateOf(grade.sharpen.coerceIn(0f, 1f)) }
    var draftSmooth by remember(grade.skinSmooth) { mutableFloatStateOf(grade.skinSmooth.coerceIn(0f, 1f)) }
    var draftWhiten by remember(grade.skinWhiten) { mutableFloatStateOf(grade.skinWhiten.coerceIn(0f, 1f)) }
    var draftRosy by remember(grade.skinRosy) { mutableFloatStateOf(grade.skinRosy.coerceIn(0f, 1f)) }

    DsSectionHeader(stringResource(R.string.video_trans_section_header))
    UniformOptionGrid(
        options = TRANSITION_OPTIONS.map { (k, resId) -> k to stringResource(resId) },
        selected = activeTransition,
        onSelect = { kind -> onSelectTransition(kind, draftTransMs.roundToInt()) },
    )
    if (activeTransition != TransitionKind.NONE) {
        DsCard(
            containerColor = dsGroupedCardColor(),
            contentPadding = PaddingValues(0.dp),
        ) {
            LabeledSliderRow(
                label = stringResource(R.string.video_trans_duration),
                valueText = "${draftTransMs.roundToInt()}ms",
                value = draftTransMs,
                valueRange = 120f..800f,
                onValueChange = { draftTransMs = it },
                onValueChangeFinished = { onSelectTransition(activeTransition, draftTransMs.roundToInt()) },
            )
        }
    }

    DsSectionHeader(stringResource(R.string.video_color_section_header))
    UniformOptionGrid(
        options = COLOR_PRESET_OPTIONS.map { (k, resId) -> k to stringResource(resId) },
        selected = grade.preset,
        onSelect = { preset ->
            onSelectColorGrade(
                if (preset == null && draftBrightness == 0f && draftContrast == 0f && draftSaturation == 0f && grade.lutPath.isNullOrBlank()) {
                    null
                } else {
                    grade.copy(preset = preset)
                },
            )
        },
    )
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = stringResource(R.string.video_color_brightness),
            valueText = "${(draftBrightness * 100f).roundToInt()}",
            value = draftBrightness,
            valueRange = -0.5f..0.5f,
            onValueChange = { draftBrightness = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(brightness = draftBrightness)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_color_contrast),
            valueText = "${(draftContrast * 100f).roundToInt()}",
            value = draftContrast,
            valueRange = -0.5f..0.5f,
            onValueChange = { draftContrast = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(contrast = draftContrast)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_color_saturation),
            valueText = "${(draftSaturation * 100f).roundToInt()}",
            value = draftSaturation,
            valueRange = -1f..1f,
            onValueChange = { draftSaturation = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(saturation = draftSaturation)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_color_temperature),
            valueText = "${(draftTemp * 100f).roundToInt()}",
            value = draftTemp,
            valueRange = -1f..1f,
            onValueChange = { draftTemp = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(temperature = draftTemp)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_color_highlights),
            valueText = "${(draftHighlights * 100f).roundToInt()}",
            value = draftHighlights,
            valueRange = -1f..1f,
            onValueChange = { draftHighlights = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(highlights = draftHighlights)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_color_shadows),
            valueText = "${(draftShadows * 100f).roundToInt()}",
            value = draftShadows,
            valueRange = -1f..1f,
            onValueChange = { draftShadows = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(shadows = draftShadows)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_color_sharpen),
            valueText = "${(draftSharpen * 100f).roundToInt()}%",
            value = draftSharpen,
            valueRange = 0f..1f,
            onValueChange = { draftSharpen = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(sharpen = draftSharpen)) },
        )
        if (!grade.isIdentity()) {
            SheetRowDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
                horizontalArrangement = Arrangement.End,
            ) {
                DsButton(
                    text = stringResource(R.string.video_color_reset),
                    onClick = {
                        draftBrightness = 0f
                        draftContrast = 0f
                        draftSaturation = 0f
                        draftTemp = 0f
                        draftHighlights = 0f
                        draftShadows = 0f
                        draftSharpen = 0f
                        draftSmooth = 0f
                        draftWhiten = 0f
                        draftRosy = 0f
                        onSelectColorGrade(null)
                    },
                    kind = DsButtonKind.TEXT,
                    size = DsButtonSize.COMPACT,
                )
            }
        }
    }

    DsSectionHeader(stringResource(R.string.video_beauty_section_header))
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = stringResource(R.string.video_beauty_smooth),
            valueText = "${(draftSmooth * 100f).roundToInt()}%",
            value = draftSmooth,
            valueRange = 0f..1f,
            onValueChange = { draftSmooth = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(skinSmooth = draftSmooth)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_beauty_brighten),
            valueText = "${(draftWhiten * 100f).roundToInt()}%",
            value = draftWhiten,
            valueRange = 0f..1f,
            onValueChange = { draftWhiten = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(skinWhiten = draftWhiten)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_beauty_rosy),
            valueText = "${(draftRosy * 100f).roundToInt()}%",
            value = draftRosy,
            valueRange = 0f..1f,
            onValueChange = { draftRosy = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(skinRosy = draftRosy)) },
        )
        SheetRowDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm, Alignment.End),
        ) {
            DsButton(
                text = stringResource(R.string.video_beauty_preset_natural),
                onClick = {
                    draftSmooth = 0.42f
                    draftWhiten = 0.28f
                    draftRosy = 0.22f
                    onSelectColorGrade(grade.copy(skinSmooth = 0.42f, skinWhiten = 0.28f, skinRosy = 0.22f))
                },
                kind = DsButtonKind.SECONDARY,
                size = DsButtonSize.COMPACT,
            )
            if (draftSmooth > 0.005f || draftWhiten > 0.005f || draftRosy > 0.005f) {
                DsButton(
                    text = stringResource(R.string.video_beauty_reset),
                    onClick = {
                        draftSmooth = 0f
                        draftWhiten = 0f
                        draftRosy = 0f
                        onSelectColorGrade(grade.copy(skinSmooth = 0f, skinWhiten = 0f, skinRosy = 0f))
                    },
                    kind = DsButtonKind.TEXT,
                    size = DsButtonSize.COMPACT,
                )
            }
        }
    }
}

private val SPEED_CURVE_PRESETS = listOf(
    null to R.string.video_speed_normal,
    "hero_time" to R.string.video_speed_hero_time,
    "montage" to R.string.video_speed_montage,
    "bullet" to R.string.video_speed_bullet,
    "jump_cut" to R.string.video_speed_jump_cut,
    "flash_in" to R.string.video_speed_flash_in,
    "flash_out" to R.string.video_speed_flash_out,
)

@Composable
internal fun FreeCropControlsSection(
    cropRect: CropRect?,
    scale: Float,
    onApplyCustomCrop: (CropRect?, Float) -> Unit,
) {
    val initialRect = cropRect ?: CropRect()
    var insetX by remember(cropRect) {
        mutableFloatStateOf(((initialRect.left + (1f - initialRect.right)) * 0.5f).coerceIn(0f, 0.35f))
    }
    var insetY by remember(cropRect) {
        mutableFloatStateOf(((initialRect.top + (1f - initialRect.bottom)) * 0.5f).coerceIn(0f, 0.35f))
    }
    var draftScale by remember(scale) { mutableFloatStateOf(scale.coerceIn(0.5f, 3f)) }

    fun commit() {
        val rect = if (insetX < 0.005f && insetY < 0.005f) {
            null
        } else {
            CropRect(
                left = insetX.coerceIn(0f, 0.35f),
                top = insetY.coerceIn(0f, 0.35f),
                right = (1f - insetX).coerceIn(0.65f, 1f),
                bottom = (1f - insetY).coerceIn(0.65f, 1f),
            )
        }
        onApplyCustomCrop(rect, draftScale)
    }

    DsSectionHeader(stringResource(R.string.video_crop_section_header))
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = stringResource(R.string.video_crop_inset_x),
            valueText = "${(insetX * 100f).roundToInt()}%",
            value = insetX,
            valueRange = 0f..0.35f,
            onValueChange = { insetX = it },
            onValueChangeFinished = ::commit,
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_crop_inset_y),
            valueText = "${(insetY * 100f).roundToInt()}%",
            value = insetY,
            valueRange = 0f..0.35f,
            onValueChange = { insetY = it },
            onValueChangeFinished = ::commit,
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = stringResource(R.string.video_crop_scale),
            valueText = String.format("%.2fx", draftScale),
            value = draftScale,
            valueRange = 0.5f..3f,
            onValueChange = { draftScale = it },
            onValueChangeFinished = ::commit,
        )
        if (insetX > 0.005f || insetY > 0.005f || kotlin.math.abs(draftScale - 1f) > 0.01f) {
            SheetRowDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
                horizontalArrangement = Arrangement.End,
            ) {
                DsButton(
                    text = stringResource(R.string.video_crop_reset),
                    onClick = {
                        insetX = 0f
                        insetY = 0f
                        draftScale = 1f
                        onApplyCustomCrop(null, 1f)
                    },
                    kind = DsButtonKind.TEXT,
                    size = DsButtonSize.COMPACT,
                )
            }
        }
    }
}

@Composable
internal fun SpeedCurveAndAudioSection(
    primaryVolume: Float,
    primaryMuted: Boolean,
    hasSpeedCurve: Boolean,
    onSetPrimaryAudio: (volume: Float?, muted: Boolean?) -> Unit,
    onApplySpeedCurve: (preset: String?, intensity: Float) -> Unit,
) {
    var draftVol by remember(primaryVolume) { mutableFloatStateOf(primaryVolume.coerceIn(0f, 2f)) }
    var selectedPreset by remember(hasSpeedCurve) { mutableStateOf<String?>(null) }
    var draftIntensity by remember { mutableFloatStateOf(0.8f) }

    DsSectionHeader(stringResource(R.string.video_audio_orig_section_header))
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = stringResource(R.string.video_audio_primary_vol),
            valueText = if (primaryMuted) stringResource(R.string.video_audio_muted) else "${(draftVol * 100f).roundToInt()}%",
            value = if (primaryMuted) 0f else draftVol,
            valueRange = 0f..2f,
            onValueChange = { draftVol = it },
            onValueChangeFinished = { onSetPrimaryAudio(draftVol, draftVol < 0.01f) },
        )
        SheetRowDivider()
        UniformToggleRow(
            title = stringResource(R.string.video_audio_primary_mute),
            checked = primaryMuted,
            onCheckedChange = { muted -> onSetPrimaryAudio(null, muted) },
        )
    }

    DsSectionHeader(stringResource(R.string.video_speed_curve_section_header))
    UniformOptionGrid(
        options = SPEED_CURVE_PRESETS.map { (k, resId) -> k to stringResource(resId) },
        selected = selectedPreset,
        onSelect = { preset ->
            selectedPreset = preset
            onApplySpeedCurve(preset, draftIntensity)
        },
    )
    if (selectedPreset != null) {
        DsCard(
            containerColor = dsGroupedCardColor(),
            contentPadding = PaddingValues(0.dp),
        ) {
            LabeledSliderRow(
                label = stringResource(R.string.video_speed_curve_intensity),
                valueText = "${(draftIntensity * 100f).roundToInt()}%",
                value = draftIntensity,
                valueRange = 0.3f..1f,
                onValueChange = { draftIntensity = it },
                onValueChangeFinished = { onApplySpeedCurve(selectedPreset, draftIntensity) },
            )
        }
    }
}

@Composable
internal fun MountedTracksInspectorSection(
    plan: EditPlan,
    onUpdateAudioTrack: (AudioTrackClip) -> Unit,
    onRemoveAudioTrack: (String) -> Unit,
    onUpdateOverlay: (OverlayItem) -> Unit,
    onRemoveOverlay: (String) -> Unit,
    onUpdatePipTrack: (PipTrackItem) -> Unit,
    onRemovePipTrack: (String) -> Unit,
) {
    val totalOutMs = plan.stats.outputDurationMs.coerceAtLeast(1000L)
    var expandedKey by remember(plan.planId) { mutableStateOf<String?>(null) }
    var editingOverlay by remember { mutableStateOf<OverlayItem?>(null) }

    if (plan.audioTracks.isNotEmpty()) {
        DsSectionHeader(stringResource(R.string.video_track_audio_section_header, plan.audioTracks.size))
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            plan.audioTracks.forEach { track ->
                val key = "audio:${track.clipId}"
                val expanded = expandedKey == key
                val roleLabel = when (track.role) {
                    AudioTrackRole.BGM -> "BGM"
                    AudioTrackRole.DUBBING -> stringResource(R.string.video_track_role_dubbing)
                    AudioTrackRole.VOICEOVER -> stringResource(R.string.video_track_role_voiceover)
                    AudioTrackRole.SFX -> stringResource(R.string.video_track_role_sfx)
                    AudioTrackRole.DETACHED_VOICE -> stringResource(R.string.video_track_role_detached_voice)
                }
                val assetName = plan.assets.firstOrNull { it.assetId == track.assetId }
                    ?.let { it.label?.takeIf { l -> l.isNotBlank() } ?: it.probe.fileName.ifBlank { it.assetId } }
                    ?: track.assetId
                val endMs = (track.outEndMs ?: totalOutMs).coerceIn(0L, totalOutMs)
                var draftVol by remember(track.clipId, track.volume) { mutableFloatStateOf(track.volume.coerceIn(0f, 2f)) }
                var draftStart by remember(track.clipId, track.outStartMs) { mutableFloatStateOf(track.outStartMs.toFloat()) }
                var draftEnd by remember(track.clipId, endMs) { mutableFloatStateOf(endMs.toFloat()) }

                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    InspectorHeaderRow(
                        title = "$roleLabel · $assetName",
                        subtitle = stringResource(R.string.video_track_audio_subtitle, VideoStudioUiLogic.formatTimecode(track.outStartMs), VideoStudioUiLogic.formatTimecode(endMs), (track.volume * 100f).roundToInt()),
                        expanded = expanded,
                        onToggle = { expandedKey = if (expanded) null else key },
                    )
                    if (expanded) {
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_track_volume),
                            valueText = "${(draftVol * 100f).roundToInt()}%",
                            value = draftVol,
                            valueRange = 0f..2f,
                            onValueChange = { draftVol = it },
                            onValueChangeFinished = { onUpdateAudioTrack(track.copy(volume = draftVol)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_track_in_point),
                            valueText = VideoStudioUiLogic.formatTimecode(draftStart.roundToLong()),
                            value = draftStart.coerceIn(0f, (draftEnd - 500f).coerceAtLeast(0f)),
                            valueRange = 0f..(draftEnd - 500f).coerceAtLeast(100f),
                            onValueChange = { draftStart = it },
                            onValueChangeFinished = {
                                onUpdateAudioTrack(track.copy(outStartMs = draftStart.roundToLong()))
                            },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_track_out_point),
                            valueText = VideoStudioUiLogic.formatTimecode(draftEnd.roundToLong()),
                            value = draftEnd.coerceIn((draftStart + 500f).coerceAtMost(totalOutMs.toFloat()), totalOutMs.toFloat()),
                            valueRange = (draftStart + 500f).coerceAtMost(totalOutMs.toFloat())..totalOutMs.toFloat().coerceAtLeast(500f),
                            onValueChange = { draftEnd = it },
                            onValueChangeFinished = {
                                onUpdateAudioTrack(track.copy(outEndMs = draftEnd.roundToLong()))
                            },
                        )
                        SheetRowDivider()
                        UniformToggleRow(
                            title = stringResource(R.string.video_track_auto_duck),
                            checked = track.duckUnderSpeech,
                            onCheckedChange = { onUpdateAudioTrack(track.copy(duckUnderSpeech = it)) },
                        )
                        SheetRowDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            DsButton(
                                text = stringResource(R.string.video_track_remove_audio),
                                onClick = { onRemoveAudioTrack(track.clipId) },
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    }
                }
            }
        }
    }

    if (plan.overlays.isNotEmpty()) {
        DsSectionHeader(stringResource(R.string.video_overlay_section_header, plan.overlays.size))
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            plan.overlays.forEach { item ->
                val key = "overlay:${item.overlayId}"
                val expanded = expandedKey == key
                val kindLabel = when (item.kind) {
                    OverlayKind.TITLE -> stringResource(R.string.video_overlay_kind_title)
                    OverlayKind.CALLOUT -> stringResource(R.string.video_overlay_kind_callout)
                    OverlayKind.LOWER_THIRD -> stringResource(R.string.video_overlay_kind_lower_third)
                    OverlayKind.WATERMARK -> stringResource(R.string.video_overlay_kind_watermark)
                    OverlayKind.STICKER -> stringResource(R.string.video_overlay_kind_sticker)
                    OverlayKind.IMAGE -> stringResource(R.string.video_overlay_kind_image)
                }
                var draftScale by remember(item.overlayId, item.scale) { mutableFloatStateOf(item.scale.coerceIn(0.6f, 1.8f)) }
                var draftStart by remember(item.overlayId, item.outStartMs) { mutableFloatStateOf(item.outStartMs.toFloat()) }
                var draftEnd by remember(item.overlayId, item.outEndMs) { mutableFloatStateOf(item.outEndMs.coerceAtMost(totalOutMs).toFloat()) }

                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    InspectorHeaderRow(
                        title = "$kindLabel · ${item.text.ifBlank { item.overlayId }}",
                        subtitle = stringResource(R.string.video_overlay_subtitle, VideoStudioUiLogic.formatTimecode(item.outStartMs), VideoStudioUiLogic.formatTimecode(item.outEndMs), (item.scale * 100f).roundToInt()),
                        expanded = expanded,
                        onToggle = { expandedKey = if (expanded) null else key },
                    )
                    if (expanded) {
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_overlay_scale),
                            valueText = "${(draftScale * 100f).roundToInt()}%",
                            value = draftScale,
                            valueRange = 0.6f..1.8f,
                            onValueChange = { draftScale = it },
                            onValueChangeFinished = { onUpdateOverlay(item.copy(scale = draftScale)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_track_in_point),
                            valueText = VideoStudioUiLogic.formatTimecode(draftStart.roundToLong()),
                            value = draftStart.coerceIn(0f, (draftEnd - 300f).coerceAtLeast(0f)),
                            valueRange = 0f..(draftEnd - 300f).coerceAtLeast(100f),
                            onValueChange = { draftStart = it },
                            onValueChangeFinished = { onUpdateOverlay(item.copy(outStartMs = draftStart.roundToLong())) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_track_out_point),
                            valueText = VideoStudioUiLogic.formatTimecode(draftEnd.roundToLong()),
                            value = draftEnd.coerceIn((draftStart + 300f).coerceAtMost(totalOutMs.toFloat()), totalOutMs.toFloat()),
                            valueRange = (draftStart + 300f).coerceAtMost(totalOutMs.toFloat())..totalOutMs.toFloat().coerceAtLeast(300f),
                            onValueChange = { draftEnd = it },
                            onValueChangeFinished = { onUpdateOverlay(item.copy(outEndMs = draftEnd.roundToLong())) },
                        )
                        SheetRowDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm, Alignment.End),
                        ) {
                            if (item.kind != OverlayKind.IMAGE && item.kind != OverlayKind.STICKER) {
                                DsButton(
                                    text = stringResource(R.string.video_overlay_edit_text),
                                    onClick = { editingOverlay = item },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            DsButton(
                                text = stringResource(R.string.video_bgm_delete),
                                onClick = { onRemoveOverlay(item.overlayId) },
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    }
                }
            }
        }
    }

    if (plan.pipTracks.isNotEmpty()) {
        DsSectionHeader(stringResource(R.string.video_pip_section_header, plan.pipTracks.size))
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            plan.pipTracks.forEach { pip ->
                val key = "pip:${pip.pipId}"
                val expanded = expandedKey == key
                var draftScale by remember(pip.pipId, pip.scale) { mutableFloatStateOf(pip.scale.coerceIn(0.18f, 0.65f)) }
                var draftX by remember(pip.pipId, pip.x) { mutableFloatStateOf(pip.x.coerceIn(0.1f, 0.9f)) }
                var draftY by remember(pip.pipId, pip.y) { mutableFloatStateOf(pip.y.coerceIn(0.1f, 0.9f)) }

                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    InspectorHeaderRow(
                        title = stringResource(R.string.video_pip_title_fmt, pip.assetId),
                        subtitle = stringResource(R.string.video_pip_subtitle, VideoStudioUiLogic.formatTimecode(pip.outStartMs), VideoStudioUiLogic.formatTimecode(pip.outEndMs), (pip.scale * 100f).roundToInt()),
                        expanded = expanded,
                        onToggle = { expandedKey = if (expanded) null else key },
                    )
                    if (expanded) {
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_pip_window_size),
                            valueText = "${(draftScale * 100f).roundToInt()}%",
                            value = draftScale,
                            valueRange = 0.18f..0.65f,
                            onValueChange = { draftScale = it },
                            onValueChangeFinished = { onUpdatePipTrack(pip.copy(scale = draftScale)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_pip_pos_x),
                            valueText = "${(draftX * 100f).roundToInt()}%",
                            value = draftX,
                            valueRange = 0.1f..0.9f,
                            onValueChange = { draftX = it },
                            onValueChangeFinished = { onUpdatePipTrack(pip.copy(x = draftX)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = stringResource(R.string.video_pip_pos_y),
                            valueText = "${(draftY * 100f).roundToInt()}%",
                            value = draftY,
                            valueRange = 0.1f..0.9f,
                            onValueChange = { draftY = it },
                            onValueChangeFinished = { onUpdatePipTrack(pip.copy(y = draftY)) },
                        )
                        SheetRowDivider()
                        UniformToggleRow(
                            title = stringResource(R.string.video_pip_mute),
                            checked = pip.muted,
                            onCheckedChange = { onUpdatePipTrack(pip.copy(muted = it)) },
                        )
                        SheetRowDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            DsButton(
                                text = stringResource(R.string.video_pip_remove),
                                onClick = { onRemovePipTrack(pip.pipId) },
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    }
                }
            }
        }
    }

    editingOverlay?.let { target ->
        DsInputDialog(
            title = stringResource(R.string.video_overlay_edit_dialog_title),
            initialValue = target.text,
            confirmLabel = stringResource(R.string.video_overlay_apply),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            placeholder = stringResource(R.string.video_overlay_edit_placeholder),
            maxLength = 60,
            onConfirm = { newText ->
                val cleaned = newText.trim()
                if (cleaned.isNotEmpty() && cleaned != target.text) {
                    onUpdateOverlay(target.copy(text = cleaned))
                }
                editingOverlay = null
            },
            onDismiss = { editingOverlay = null },
        )
    }
}

@Composable
private fun InspectorHeaderRow(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggle,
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
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (expanded) stringResource(R.string.video_caption_collapse) else stringResource(R.string.video_inspector_tune),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
internal fun LabeledSliderRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DsSlider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
        )
    }
}
