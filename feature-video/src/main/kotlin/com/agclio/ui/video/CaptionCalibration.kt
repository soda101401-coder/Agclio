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
import androidx.compose.ui.unit.dp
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
        text = if (expanded) "收起排版校准" else if (locked) "排版校准 · 已锁定" else "排版校准",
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
                DsSegmentOption(LayoutPreset.PORTRAIT, "普通竖屏"),
                DsSegmentOption(LayoutPreset.SPLIT, "上下分屏"),
                DsSegmentOption(LayoutPreset.LANDSCAPE, "横屏 16:9"),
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
        DsButton("模拟换稿", { sample = (sample + 1) % 3 }, Modifier.weight(1f), kind = DsButtonKind.SECONDARY)
        DsButton(
            text = if (locked) "解锁编辑" else "保存并锁定",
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
        Text("Agent 换稿沿用当前排版。解锁后可调整位置、字号与字形。")
        return
    }
    if (previous != null) {
        DsButton(
            text = if (missingFont) "模板字体已移除，请先重新导入" else "应用上次保存的同构图模板",
            onClick = { apply(previous.patch(plan.version)) },
            enabled = !missingFont && !studio.isApplyingPatch, kind = DsButtonKind.SECONDARY,
        )
    }
    UniformToggleRow("显示顶部文案", layout.showTitle) {
        layout = layout.copy(showTitle = it)
        if (!it) title = false
    }
    if (layout.showTitle) {
        UniformOptionGrid(listOf(false to "口播字幕", true to "顶部文案"), title) { title = it }
    }
    val y = if (layout.wide && !title) "底边 ${((1f - active.y) * 100).roundToInt()}%"
        else "Y ${((0.5f - active.y) * if (layout.wide) 1080 else 1920).roundToInt()}"
    DsSectionHeader("水平 ${(active.x * 100).roundToInt()}% · $y")
    DsSlider(accessibilityLabel = "水平位置", value = active.x, onValueChange = { update(title, active.copy(x = it)) }, valueRange = 0.1f..0.9f)
    DsSlider(accessibilityLabel = "垂直位置", value = active.y, onValueChange = { update(title, active.copy(y = it)) }, valueRange = 0.05f..0.95f)
    Row(Modifier.fillMaxWidth()) {
        DsButton("水平居中", { update(title, active.copy(x = 0.5f)) }, kind = DsButtonKind.TEXT)
        DsButton("重置排版", { layout = CaptionLayout.initial(layout.preset) }, kind = DsButtonKind.TEXT)
    }
    DsSectionHeader("字号 ${active.size.roundToInt()} · 按画面短边 1080 等比缩放")
    DsSlider(accessibilityLabel = "字号", value = active.size, onValueChange = { update(title, active.copy(size = it.roundToInt().toFloat())) }, valueRange = 24f..96f)
    UniformOptionGrid(
        listOf(TextFace.REGULAR to "常规", TextFace.BOLD to "粗体", TextFace.ITALIC to "斜体", TextFace.BOLD_ITALIC to "粗斜体"),
        active.style,
    ) { update(title, active.copy(style = it)) }
    DsSectionHeader("字体 · 在下方字体库导入")
    UniformOptionGrid(
        listOf("" to "系统默认") + studio.importedFonts.map { it.fontId to it.displayName },
        fontId.orEmpty(),
    ) { fontId = it.ifBlank { null } }
    UniformToggleRow("顶部文案使用同款字体", useTitleFont) { useTitleFont = it }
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
    val text = listOf(actual?.text ?: "我当时真的愣住了", "再往前走一段吧", "我们赶上了日出")[sample]
    val heading = plan.overlays.firstOrNull { it.kind == OverlayKind.TITLE && current in it.outStartMs until it.outEndMs }
    val title = listOf(heading?.text ?: "POV：我是一个老师", "我只是一个妈妈", "第一次独自旅行")[sample]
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
    val label = if (frame == null) "纯色底图" else "原片取帧"
    Text("$label · 样例文字仅供校准，保存将应用所选画幅和排版。", style = MaterialTheme.typography.bodySmall)
}
