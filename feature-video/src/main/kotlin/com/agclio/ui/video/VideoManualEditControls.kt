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

private val VISUAL_EFFECT_OPTIONS: List<Pair<VisualEffectKind?, String>> = listOf(
    null to "无特效",
    VisualEffectKind.GLITCH to "故障干扰",
    VisualEffectKind.CHROMATIC to "RGB 色散",
    VisualEffectKind.FILM_GRAIN to "胶片颗粒",
    VisualEffectKind.BLOOM to "梦幻柔光",
    VisualEffectKind.VHS to "VHS 复古",
    VisualEffectKind.RADIAL_BLUR to "径向模糊",
    VisualEffectKind.FLASH_BLACK to "闪黑卡点",
    VisualEffectKind.RETRO_WARM to "复古暗房",
    VisualEffectKind.NEON_EDGE to "霓虹描边",
    VisualEffectKind.PIXELATE to "像素马赛克",
    VisualEffectKind.HEARTBEAT to "心跳缩放",
    VisualEffectKind.MICRO_SHAKE to "手持微震",
    VisualEffectKind.ZOOM_PUNCH to "推近冲击",
    VisualEffectKind.SHAKE to "画面震动",
    VisualEffectKind.VIGNETTE to "暗角氛围",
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

    DsSectionHeader("画面特效库（16 种 GPU 实时特效）")
    UniformOptionGrid(
        options = VISUAL_EFFECT_OPTIONS,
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
                label = "特效强度",
                valueText = "${(draftIntensity * 100f).roundToInt()}%",
                value = draftIntensity,
                valueRange = 0.1f..1f,
                onValueChange = { draftIntensity = it },
                onValueChangeFinished = { onSelectEffect(active.kind, draftIntensity) },
            )
        }
    }
}

private val TRANSITION_OPTIONS: List<Pair<TransitionKind, String>> = listOf(
    TransitionKind.NONE to "无转场",
    TransitionKind.FADE_BLACK to "黑场渐隐",
    TransitionKind.FLASH_WHITE to "闪白切镜",
    TransitionKind.ZOOM_IN to "放大冲镜",
    TransitionKind.ZOOM_OUT to "拉远切镜",
    TransitionKind.SLIDE_LEFT to "左推切镜",
    TransitionKind.SLIDE_RIGHT to "右推切镜",
    TransitionKind.SLIDE_UP to "上滑切镜",
    TransitionKind.WIPE_LEFT to "擦除左扫",
    TransitionKind.CIRCLE_IRIS to "圆形光圈",
    TransitionKind.BLUR_DISSOLVE to "模糊溶图",
    TransitionKind.GLITCH_CUT to "故障切镜",
    TransitionKind.SPIN_BLUR to "旋转甩镜",
)

private val COLOR_PRESET_OPTIONS: List<Pair<String?, String>> = listOf(
    null to "原片色彩",
    "cinematic" to "电影青橙",
    "film_kodak" to "柯达胶片",
    "fuji_clean" to "富士清新",
    "golden_hour" to "日落黄金",
    "warm" to "暖阳通透",
    "cool" to "冷调质感",
    "vivid" to "鲜明高饱和",
    "cyber_neon" to "霓虹夜景",
    "matte_fade" to "褪色暗房",
    "bw" to "高对比黑白",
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

    DsSectionHeader("镜头转场库（12 种 GPU 转场）")
    UniformOptionGrid(
        options = TRANSITION_OPTIONS,
        selected = activeTransition,
        onSelect = { kind -> onSelectTransition(kind, draftTransMs.roundToInt()) },
    )
    if (activeTransition != TransitionKind.NONE) {
        DsCard(
            containerColor = dsGroupedCardColor(),
            contentPadding = PaddingValues(0.dp),
        ) {
            LabeledSliderRow(
                label = "转场时长",
                valueText = "${draftTransMs.roundToInt()}ms",
                value = draftTransMs,
                valueRange = 120f..800f,
                onValueChange = { draftTransMs = it },
                onValueChangeFinished = { onSelectTransition(activeTransition, draftTransMs.roundToInt()) },
            )
        }
    }

    DsSectionHeader("电影调色与滤镜（10 种预设 + 手动微调）")
    UniformOptionGrid(
        options = COLOR_PRESET_OPTIONS,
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
            label = "亮度",
            valueText = "${(draftBrightness * 100f).roundToInt()}",
            value = draftBrightness,
            valueRange = -0.5f..0.5f,
            onValueChange = { draftBrightness = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(brightness = draftBrightness)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "对比度",
            valueText = "${(draftContrast * 100f).roundToInt()}",
            value = draftContrast,
            valueRange = -0.5f..0.5f,
            onValueChange = { draftContrast = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(contrast = draftContrast)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "饱和度",
            valueText = "${(draftSaturation * 100f).roundToInt()}",
            value = draftSaturation,
            valueRange = -1f..1f,
            onValueChange = { draftSaturation = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(saturation = draftSaturation)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "色温（冷↔暖）",
            valueText = "${(draftTemp * 100f).roundToInt()}",
            value = draftTemp,
            valueRange = -1f..1f,
            onValueChange = { draftTemp = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(temperature = draftTemp)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "高光",
            valueText = "${(draftHighlights * 100f).roundToInt()}",
            value = draftHighlights,
            valueRange = -1f..1f,
            onValueChange = { draftHighlights = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(highlights = draftHighlights)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "阴影",
            valueText = "${(draftShadows * 100f).roundToInt()}",
            value = draftShadows,
            valueRange = -1f..1f,
            onValueChange = { draftShadows = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(shadows = draftShadows)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "锐化",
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
                    text = "重置调色",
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

    DsSectionHeader("口播轻美颜（纯 GPU · 零模型体积）")
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = "自然磨皮",
            valueText = "${(draftSmooth * 100f).roundToInt()}%",
            value = draftSmooth,
            valueRange = 0f..1f,
            onValueChange = { draftSmooth = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(skinSmooth = draftSmooth)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "肤色提亮",
            valueText = "${(draftWhiten * 100f).roundToInt()}%",
            value = draftWhiten,
            valueRange = 0f..1f,
            onValueChange = { draftWhiten = it },
            onValueChangeFinished = { onSelectColorGrade(grade.copy(skinWhiten = draftWhiten)) },
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "气色红润",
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
                text = "一键自然口播",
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
                    text = "重置美颜",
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
    null to "匀速 1.0x",
    "hero_time" to "英雄时刻",
    "montage" to "蒙太奇",
    "bullet" to "子弹时间",
    "jump_cut" to "跳切加速",
    "flash_in" to "闪入",
    "flash_out" to "闪出",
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

    DsSectionHeader("自由裁切与画面缩放")
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = "左右裁切收边",
            valueText = "${(insetX * 100f).roundToInt()}%",
            value = insetX,
            valueRange = 0f..0.35f,
            onValueChange = { insetX = it },
            onValueChangeFinished = ::commit,
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "上下裁切收边",
            valueText = "${(insetY * 100f).roundToInt()}%",
            value = insetY,
            valueRange = 0f..0.35f,
            onValueChange = { insetY = it },
            onValueChangeFinished = ::commit,
        )
        SheetRowDivider()
        LabeledSliderRow(
            label = "主画面缩放（缩小↔放大）",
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
                    text = "重置裁切与缩放",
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

    DsSectionHeader("原声音量")
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        LabeledSliderRow(
            label = "主视频原声",
            valueText = if (primaryMuted) "静音" else "${(draftVol * 100f).roundToInt()}%",
            value = if (primaryMuted) 0f else draftVol,
            valueRange = 0f..2f,
            onValueChange = { draftVol = it },
            onValueChangeFinished = { onSetPrimaryAudio(draftVol, draftVol < 0.01f) },
        )
        SheetRowDivider()
        UniformToggleRow(
            title = "主视频静音",
            checked = primaryMuted,
            onCheckedChange = { muted -> onSetPrimaryAudio(null, muted) },
        )
    }

    DsSectionHeader("曲线变速预设")
    UniformOptionGrid(
        options = SPEED_CURVE_PRESETS,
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
                label = "变速曲线强度",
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
        DsSectionHeader("音轨微调（${plan.audioTracks.size}）")
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            plan.audioTracks.forEach { track ->
                val key = "audio:${track.clipId}"
                val expanded = expandedKey == key
                val roleLabel = when (track.role) {
                    AudioTrackRole.BGM -> "BGM"
                    AudioTrackRole.DUBBING -> "逐句配音"
                    AudioTrackRole.VOICEOVER -> "配音"
                    AudioTrackRole.SFX -> "音效"
                    AudioTrackRole.DETACHED_VOICE -> "分离人声"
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
                        subtitle = "${VideoStudioUiLogic.formatTimecode(track.outStartMs)}–${VideoStudioUiLogic.formatTimecode(endMs)} · 音量 ${(track.volume * 100f).roundToInt()}%",
                        expanded = expanded,
                        onToggle = { expandedKey = if (expanded) null else key },
                    )
                    if (expanded) {
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "轨道音量",
                            valueText = "${(draftVol * 100f).roundToInt()}%",
                            value = draftVol,
                            valueRange = 0f..2f,
                            onValueChange = { draftVol = it },
                            onValueChangeFinished = { onUpdateAudioTrack(track.copy(volume = draftVol)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "入点时间",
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
                            label = "出点时间",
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
                            title = "说话时自动闪避",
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
                                text = "移除该音轨",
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
        DsSectionHeader("标题与贴字微调（${plan.overlays.size}）")
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            plan.overlays.forEach { item ->
                val key = "overlay:${item.overlayId}"
                val expanded = expandedKey == key
                val kindLabel = when (item.kind) {
                    OverlayKind.TITLE -> "标题"
                    OverlayKind.CALLOUT -> "贴字"
                    OverlayKind.LOWER_THIRD -> "角标"
                    OverlayKind.WATERMARK -> "水印"
                    OverlayKind.STICKER -> "贴纸"
                    OverlayKind.IMAGE -> "图片"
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
                        subtitle = "${VideoStudioUiLogic.formatTimecode(item.outStartMs)}–${VideoStudioUiLogic.formatTimecode(item.outEndMs)} · 缩放 ${(item.scale * 100f).roundToInt()}%",
                        expanded = expanded,
                        onToggle = { expandedKey = if (expanded) null else key },
                    )
                    if (expanded) {
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "缩放比例",
                            valueText = "${(draftScale * 100f).roundToInt()}%",
                            value = draftScale,
                            valueRange = 0.6f..1.8f,
                            onValueChange = { draftScale = it },
                            onValueChangeFinished = { onUpdateOverlay(item.copy(scale = draftScale)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "入点时间",
                            valueText = VideoStudioUiLogic.formatTimecode(draftStart.roundToLong()),
                            value = draftStart.coerceIn(0f, (draftEnd - 300f).coerceAtLeast(0f)),
                            valueRange = 0f..(draftEnd - 300f).coerceAtLeast(100f),
                            onValueChange = { draftStart = it },
                            onValueChangeFinished = { onUpdateOverlay(item.copy(outStartMs = draftStart.roundToLong())) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "出点时间",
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
                                    text = "修改文案",
                                    onClick = { editingOverlay = item },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            DsButton(
                                text = "删除",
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
        DsSectionHeader("画中画微调（${plan.pipTracks.size}）")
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
                        title = "画中画 · ${pip.assetId}",
                        subtitle = "${VideoStudioUiLogic.formatTimecode(pip.outStartMs)}–${VideoStudioUiLogic.formatTimecode(pip.outEndMs)} · 大小 ${(pip.scale * 100f).roundToInt()}%",
                        expanded = expanded,
                        onToggle = { expandedKey = if (expanded) null else key },
                    )
                    if (expanded) {
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "窗口大小",
                            valueText = "${(draftScale * 100f).roundToInt()}%",
                            value = draftScale,
                            valueRange = 0.18f..0.65f,
                            onValueChange = { draftScale = it },
                            onValueChangeFinished = { onUpdatePipTrack(pip.copy(scale = draftScale)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "水平位置",
                            valueText = "${(draftX * 100f).roundToInt()}%",
                            value = draftX,
                            valueRange = 0.1f..0.9f,
                            onValueChange = { draftX = it },
                            onValueChangeFinished = { onUpdatePipTrack(pip.copy(x = draftX)) },
                        )
                        SheetRowDivider()
                        LabeledSliderRow(
                            label = "垂直位置",
                            valueText = "${(draftY * 100f).roundToInt()}%",
                            value = draftY,
                            valueRange = 0.1f..0.9f,
                            onValueChange = { draftY = it },
                            onValueChangeFinished = { onUpdatePipTrack(pip.copy(y = draftY)) },
                        )
                        SheetRowDivider()
                        UniformToggleRow(
                            title = "画中画静音",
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
                                text = "移除画中画",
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
            title = "修改贴字文案",
            initialValue = target.text,
            confirmLabel = "应用",
            dismissLabel = "取消",
            placeholder = "输入新的标题或贴字内容",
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
            text = if (expanded) "收起" else "微调",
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
