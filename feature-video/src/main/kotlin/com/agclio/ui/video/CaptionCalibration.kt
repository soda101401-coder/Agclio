package com.agclio.ui.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import com.agclio.ui.designsystem.DsSlider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.core.video.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSquircleShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun CaptionCalibration(
    studio: VideoStudioUiState,
    plan: EditPlan,
    style: CaptionStyleConfig,
    apply: (EditPatch) -> Unit,
) {
    val context = LocalContext.current
    val saved = style.layout
    val locked = saved?.locked == true
    var expanded by remember(plan.planId) { mutableStateOf(false) }
    DsButton(
        text = stringResource(if (expanded) R.string.video_calib_collapse else if (locked) R.string.video_calib_locked_label else R.string.video_calib_label),
        onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth(), kind = DsButtonKind.SECONDARY,
    )
    if (!expanded) return

    val prefs = remember(context) { context.getSharedPreferences("video_typography", Context.MODE_PRIVATE) }
    val initial = if (plan.aspectRatio == AspectRatio.LANDSCAPE_16X9) LayoutPreset.LANDSCAPE else LayoutPreset.PORTRAIT
    var layout by remember(plan.planId, saved) { mutableStateOf(saved ?: CaptionLayout.initial(initial)) }
    var title by remember(plan.planId) { mutableStateOf(false) }
    var sample by remember(plan.planId) { mutableIntStateOf(0) }
    var fontId by remember(plan.planId, plan.captionFontId) { mutableStateOf(plan.captionFontId) }
    var useTitleFont by remember(plan.planId, plan.applyFontToTitles) { mutableStateOf(plan.applyFontToTitles) }
    val active = if (title) layout.title else layout.caption
    fun update(isTitle: Boolean, point: TextPlacement) {
        title = isTitle
        val bounded = point.copy(x = point.x.coerceIn(0.1f, 0.9f), y = point.y.coerceIn(0.05f, 0.95f))
        layout = if (isTitle) layout.copy(title = bounded) else layout.copy(caption = bounded)
    }
    val preset = plan.captionPreset.takeUnless { it == CaptionPreset.OFF } ?: CaptionPreset.CLEAN
    val template = TypographyTemplate(style.copy(layout = layout), fontId, useTitleFont, preset)
    val storageKey = layout.preset.name
    val previous = remember(storageKey, plan.version) {
        prefs.getString(storageKey, null)?.let { TypographyTemplate.decode(it) }
    }
    val missingFont = previous != null && previous.fontId != null && studio.importedFonts.none { it.fontId == previous.fontId }
    if (!locked) {
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(LayoutPreset.PORTRAIT, stringResource(R.string.video_calib_preset_portrait)),
                DsSegmentOption(LayoutPreset.SPLIT, stringResource(R.string.video_calib_preset_split)),
                DsSegmentOption(LayoutPreset.LANDSCAPE, stringResource(R.string.video_calib_preset_landscape)),
            ),
            selected = layout.preset,
            onSelect = { layout = CaptionLayout.initial(it) },
            modifier = Modifier.fillMaxWidth(), equalWidth = true, size = DsSlidingSelectorSize.Slim,
        )
    }
    CalibrationStage(studio, plan, template, sample, if (locked) null else title) { isTitle, x, y ->
        val point = if (isTitle) layout.title else layout.caption
        fun snap(value: Float) = if (abs(value - 0.5f) < 0.006f) 0.5f else value
        update(isTitle, point.copy(x = snap(x), y = snap(y)))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsButton(stringResource(R.string.video_calib_sample_switch), { sample = (sample + 1) % 3 }, Modifier.weight(1f), kind = DsButtonKind.SECONDARY)
        DsButton(
            text = stringResource(if (locked) R.string.video_calib_unlock else R.string.video_calib_save_lock),
            onClick = {
                val next = template.copy(
                    style = style.copy(layout = layout.copy(locked = !locked)),
                    preset = if (locked) plan.captionPreset else preset,
                )
                if (!locked) prefs.edit().putString(storageKey, next.encode()).apply()
                apply(next.patch(plan.version))
            },
            modifier = Modifier.weight(1f), enabled = !studio.isApplyingPatch,
        )
    }
    if (locked) {
        Text(
            text = stringResource(R.string.video_calib_locked_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    if (previous != null) {
        DsButton(
            text = stringResource(if (missingFont) R.string.video_calib_missing_font else R.string.video_calib_apply_saved),
            onClick = { apply(previous.patch(plan.version)) },
            enabled = !missingFont && !studio.isApplyingPatch, kind = DsButtonKind.SECONDARY,
        )
    }
    UniformToggleRow(stringResource(R.string.video_calib_show_title), layout.showTitle) {
        layout = layout.copy(showTitle = it)
        if (!it) title = false
    }
    if (layout.showTitle) {
        UniformOptionGrid(listOf(false to stringResource(R.string.video_calib_target_caption), true to stringResource(R.string.video_calib_target_title)), title) { title = it }
    }
    val y = if (layout.wide && !title) stringResource(R.string.video_calib_bottom_pct, ((1f - active.y) * 100).roundToInt())
        else stringResource(R.string.video_calib_y_offset, ((0.5f - active.y) * if (layout.wide) 1080 else 1920).roundToInt())
    DsSectionHeader(stringResource(R.string.video_calib_pos_header, (active.x * 100).roundToInt(), y))
    DsSlider(accessibilityLabel = stringResource(R.string.video_calib_a11y_horizontal), value = active.x, onValueChange = { update(title, active.copy(x = it)) }, valueRange = 0.1f..0.9f)
    DsSlider(accessibilityLabel = stringResource(R.string.video_calib_a11y_vertical), value = active.y, onValueChange = { update(title, active.copy(y = it)) }, valueRange = 0.05f..0.95f)
    Row(Modifier.fillMaxWidth()) {
        DsButton(stringResource(R.string.video_calib_center_x), { update(title, active.copy(x = 0.5f)) }, kind = DsButtonKind.TEXT)
        DsButton(stringResource(R.string.video_calib_reset), { layout = CaptionLayout.initial(layout.preset) }, kind = DsButtonKind.TEXT)
    }
    DsSectionHeader(stringResource(R.string.video_calib_size_header, active.size.roundToInt()))
    DsSlider(accessibilityLabel = stringResource(R.string.video_calib_a11y_size), value = active.size, onValueChange = { update(title, active.copy(size = it.roundToInt().toFloat())) }, valueRange = 24f..96f)
    UniformOptionGrid(
        listOf(
            TextFace.REGULAR to stringResource(R.string.video_calib_face_regular),
            TextFace.BOLD to stringResource(R.string.video_calib_face_bold),
            TextFace.ITALIC to stringResource(R.string.video_calib_face_italic),
            TextFace.BOLD_ITALIC to stringResource(R.string.video_calib_face_bold_italic),
        ),
        active.style,
    ) { update(title, active.copy(style = it)) }
    DsSectionHeader(stringResource(R.string.video_calib_font_header))
    UniformOptionGrid(
        listOf("" to stringResource(R.string.video_calib_font_system)) + studio.importedFonts.map { it.fontId to it.displayName },
        fontId.orEmpty(),
    ) { fontId = it.ifBlank { null } }
    UniformToggleRow(stringResource(R.string.video_calib_apply_font_title), useTitleFont) { useTitleFont = it }
}

@Composable
private fun CalibrationStage(
    studio: VideoStudioUiState,
    plan: EditPlan,
    template: TypographyTemplate,
    sample: Int,
    editingTitle: Boolean?,
    move: (Boolean, Float, Float) -> Unit,
) {
    val layout = requireNotNull(template.style.layout)
    val context = LocalContext.current
    val uri = studio.sourceUri
    val sourceMs = remember(plan.planId) { studio.currentSourceMs }
    val frame by produceState<Bitmap?>(null, uri, sourceMs) {
        value = null
        if (uri != null) value = withContext(Dispatchers.IO) {
            runCatching {
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(context, uri)
                    if (Build.VERSION.SDK_INT >= 27) {
                        reader.getScaledFrameAtTime(sourceMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 720, 720)
                    } else reader.getFrameAtTime(sourceMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                } finally {
                    reader.release()
                }
            }.getOrNull()
        }
    }
    val current = VideoStudioUiLogic.mapSourceToOutputMs(plan, sourceMs)
    val actual = VideoStudioUiLogic.findActiveCaption(plan, current)
    val text = listOf(
        actual?.text ?: stringResource(R.string.video_calib_sample_caption_1),
        stringResource(R.string.video_calib_sample_caption_2),
        stringResource(R.string.video_calib_sample_caption_3),
    )[sample]
    val heading = plan.overlays.firstOrNull { it.kind == OverlayKind.TITLE && current in it.outStartMs until it.outEndMs }
    val title = listOf(
        heading?.text ?: stringResource(R.string.video_calib_sample_title_1),
        stringResource(R.string.video_calib_sample_title_2),
        stringResource(R.string.video_calib_sample_title_3),
    )[sample]
    Box(
        Modifier.fillMaxWidth().heightIn(max = 340.dp).clip(DsSquircleShape(AgclioDesign.radii.lg)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.aspectRatio(if (layout.wide) 16f / 9f else 9f / 16f).clip(DsSquircleShape(AgclioDesign.radii.sm))) {
            frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            if (editingTitle != null) Canvas(Modifier.fillMaxSize()) {
                val guide = Color.White.copy(alpha = 0.35f)
                val margin = if (layout.wide) 0.15f else 0.1f
                for (x in listOf(margin, 0.5f, 1f - margin)) {
                    drawLine(guide, Offset(size.width * x, 0f), Offset(size.width * x, size.height))
                }
                drawLine(guide, Offset(0f, center.y), Offset(size.width, center.y))
            }
            TemplateLayers(
                template.style, template.fontId, template.applyFontToTitles, template.preset, plan.safeZone,
                CaptionEvent(1, 0L, 2000L, text), 500L,
                OverlayItem("preview", text = title, subtitle = if (sample == 0) heading?.subtitle else null, outStartMs = 0, outEndMs = 2000),
                editingTitle, move,
            )
        }
    }
    val label = stringResource(if (frame == null) R.string.video_calib_bg_solid else R.string.video_calib_bg_frame)
    Text(
        text = stringResource(R.string.video_calib_stage_note, label),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
