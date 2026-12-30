package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.CaptionBackground
import com.agclio.core.video.CaptionBackgroundStyle
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionStyleConfig
import com.agclio.core.video.ImportedFont
import com.agclio.core.video.VideoFontLibrary
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSlider
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import java.util.Locale

private val CAPTION_BG_SWATCHES = listOf(
    Triple("#000000", "纯黑", "#FFFFFF"),
    Triple("#FFFFFF", "纯白", "#111215"),
    Triple("#FFD166", "暖黄", "#111215"),
    Triple("#D93829", "砖红", "#FFFFFF"),
    Triple("#1B3A5C", "深靛", "#FFFFFF"),
)

private val CAPTION_TEXT_SWATCHES = listOf(
    "#FFFFFF" to "白",
    "#111215" to "黑",
    "#FFD166" to "黄",
)

@Composable
internal fun VideoCaptionSheet(
    studio: VideoStudioUiState,
    onApplyLayout: (com.agclio.core.video.EditPatch) -> Unit,
    selectedPreset: CaptionPreset,
    captionStyle: CaptionStyleConfig?,
    selectedFontId: String?,
    applyFontToTitles: Boolean,
    importedFonts: List<ImportedFont>,
    isImportingFont: Boolean,
    onSelectPreset: (CaptionPreset) -> Unit,
    onUpdateCaptionStyle: (CaptionStyleConfig) -> Unit,
    onSelectFont: (String?) -> Unit,
    onImportFont: () -> Unit,
    onDeleteFont: (String) -> Unit,
    onToggleApplyFontToTitles: (Boolean) -> Unit,
    showBilingualCaptions: Boolean = true,
    captionTranslations: Map<Int, String> = emptyMap(),
    onToggleBilingualCaptions: (Boolean) -> Unit = {},
    onSaveCaptionTranslations: (Map<Int, String>) -> Unit = {},
    onClearCaptionTranslations: () -> Unit = {},
    onOpenBilingualDubbing: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val effectiveStyle = captionStyle ?: CaptionStyleConfig(
        textColor = if (selectedPreset == CaptionPreset.BOLD_CARD) "#FFD166" else "#FFFFFF",
        outline = selectedPreset == CaptionPreset.CLEAN,
        softFadeMs = 120,
        background = when (selectedPreset) {
            CaptionPreset.BOLD_CARD -> CaptionBackground(
                style = CaptionBackgroundStyle.BLOCK,
                color = "#14171F",
                alpha = 0.88f,
            )
            CaptionPreset.MINIMAL -> CaptionBackground(
                style = CaptionBackgroundStyle.GRADIENT_FADE,
                color = "#000000",
                alpha = 0.68f,
            )
            else -> null
        },
    )
    val bgStyle = effectiveStyle.background?.style ?: CaptionBackgroundStyle.NONE
    val bg = effectiveStyle.background ?: CaptionBackground(style = bgStyle)

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "字幕与字体", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            studio.plan?.let { plan ->
                CaptionCalibration(studio, plan, effectiveStyle, onApplyLayout)
            }
            DsSectionHeader("底色条样式")
            UniformOptionGrid(
                options = listOf(
                    CaptionBackgroundStyle.NONE to "无底色",
                    CaptionBackgroundStyle.GRADIENT_FADE to "渐隐底条",
                    CaptionBackgroundStyle.PER_LINE to "逐行底条",
                    CaptionBackgroundStyle.BLOCK to "整块底框",
                ),
                selected = bgStyle,
                onSelect = { nextBgStyle ->
                    val nextBg = if (nextBgStyle == CaptionBackgroundStyle.NONE) {
                        null
                    } else {
                        bg.copy(style = nextBgStyle)
                    }
                    onUpdateCaptionStyle(effectiveStyle.copy(background = nextBg))
                },
            )

            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (bgStyle != CaptionBackgroundStyle.NONE) {
                        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            Text(
                                text = "底色",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val bgIsCustom = CAPTION_BG_SWATCHES.none { it.first.equals(bg.color, ignoreCase = true) }
                                if (bgIsCustom) {
                                    ColorSwatchDot(hex = bg.color, selected = true, onClick = {})
                                }
                                CAPTION_BG_SWATCHES.forEach { (hex, _, autoText) ->
                                    ColorSwatchDot(
                                        hex = hex,
                                        selected = bg.color.equals(hex, ignoreCase = true),
                                        onClick = {
                                            onUpdateCaptionStyle(
                                                effectiveStyle.copy(
                                                    textColor = autoText,
                                                    background = bg.copy(style = bgStyle, color = hex),
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                        Text(
                            text = "字色",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val textIsCustom = CAPTION_TEXT_SWATCHES.none { it.first.equals(effectiveStyle.textColor, ignoreCase = true) }
                            if (textIsCustom) {
                                ColorSwatchDot(hex = effectiveStyle.textColor, selected = true, onClick = {})
                            }
                            CAPTION_TEXT_SWATCHES.forEach { (hex, _) ->
                                ColorSwatchDot(
                                    hex = hex,
                                    selected = effectiveStyle.textColor.equals(hex, ignoreCase = true),
                                    onClick = {
                                        onUpdateCaptionStyle(effectiveStyle.copy(textColor = hex))
                                    },
                                )
                            }
                        }
                    }
                }

                if (bgStyle != CaptionBackgroundStyle.NONE) {
                    var draftAlpha by remember(bg.alpha) { mutableFloatStateOf(bg.alpha.coerceIn(0.2f, 1f)) }
                    SheetRowDivider()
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
                                text = "底色不透明度",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "${(draftAlpha * 100f).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DsSlider(
                            value = draftAlpha,
                            onValueChange = { draftAlpha = it },
                            onValueChangeFinished = {
                                onUpdateCaptionStyle(
                                    effectiveStyle.copy(background = bg.copy(style = bgStyle, alpha = draftAlpha)),
                                )
                            },
                            valueRange = 0.2f..1f,
                        )
                    }
                }

                SheetRowDivider()
                UniformToggleRow(
                    title = "文字描边",
                    checked = effectiveStyle.outline,
                    onCheckedChange = { onUpdateCaptionStyle(effectiveStyle.copy(outline = it)) },
                )
                if (effectiveStyle.outline) {
                    var draftOutlineW by remember(effectiveStyle.outlineWidth) {
                        mutableFloatStateOf(effectiveStyle.outlineWidth.coerceIn(0.1f, 1f))
                    }
                    SheetRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "描边色",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val outlineSwatches = listOf("#0C0C0E", "#1E3A8A", "#7C2D12", "#FFFFFF")
                            if (outlineSwatches.none { it.equals(effectiveStyle.outlineColor, ignoreCase = true) }) {
                                ColorSwatchDot(hex = effectiveStyle.outlineColor, selected = true, onClick = {})
                            }
                            outlineSwatches.forEach { hex ->
                                ColorSwatchDot(
                                    hex = hex,
                                    selected = effectiveStyle.outlineColor.equals(hex, ignoreCase = true),
                                    onClick = { onUpdateCaptionStyle(effectiveStyle.copy(outlineColor = hex)) },
                                )
                            }
                        }
                    }
                    LabeledSliderRow(
                        label = "描边粗细",
                        valueText = "${(draftOutlineW * 100f).toInt()}%",
                        value = draftOutlineW,
                        valueRange = 0.1f..1f,
                        onValueChange = { draftOutlineW = it },
                        onValueChangeFinished = {
                            onUpdateCaptionStyle(effectiveStyle.copy(outlineWidth = draftOutlineW))
                        },
                    )
                }
                SheetRowDivider()
                UniformToggleRow(
                    title = "柔和渐隐进出",
                    checked = effectiveStyle.softFadeMs > 0,
                    onCheckedChange = { enabled ->
                        onUpdateCaptionStyle(effectiveStyle.copy(softFadeMs = if (enabled) 120 else 0))
                    },
                )
                if (effectiveStyle.softFadeMs > 0) {
                    var draftFadeMs by remember(effectiveStyle.softFadeMs) {
                        mutableFloatStateOf(effectiveStyle.softFadeMs.toFloat().coerceIn(40f, 600f))
                    }
                    LabeledSliderRow(
                        label = "渐隐时长",
                        valueText = "${draftFadeMs.toInt()}ms",
                        value = draftFadeMs,
                        valueRange = 40f..600f,
                        onValueChange = { draftFadeMs = it },
                        onValueChangeFinished = {
                            onUpdateCaptionStyle(effectiveStyle.copy(softFadeMs = draftFadeMs.toInt()))
                        },
                    )
                }
                SheetRowDivider()
                UniformToggleRow(
                    title = "逐字高亮（卡拉 OK）",
                    checked = effectiveStyle.wordHighlight,
                    onCheckedChange = { enabled ->
                        onUpdateCaptionStyle(effectiveStyle.copy(wordHighlight = enabled))
                    },
                )
                if (effectiveStyle.wordHighlight) {
                    SheetRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "高亮色",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val highlightSwatches = listOf("#FFD166", "#38BDF8", "#4ADE80", "#FB7185", "#FFFFFF")
                            if (highlightSwatches.none { it.equals(effectiveStyle.highlightColor, ignoreCase = true) }) {
                                ColorSwatchDot(hex = effectiveStyle.highlightColor, selected = true, onClick = {})
                            }
                            highlightSwatches.forEach { hex ->
                                ColorSwatchDot(
                                    hex = hex,
                                    selected = effectiveStyle.highlightColor.equals(hex, ignoreCase = true),
                                    onClick = { onUpdateCaptionStyle(effectiveStyle.copy(highlightColor = hex)) },
                                )
                            }
                        }
                    }
                    SheetRowDivider()
                    UniformToggleRow(
                        title = "当前词弹跳放大",
                        checked = effectiveStyle.wordPop,
                        onCheckedChange = { enabled ->
                            onUpdateCaptionStyle(effectiveStyle.copy(wordPop = enabled))
                        },
                    )
                }
                SheetRowDivider()
                UniformToggleRow(
                    title = "显示字幕",
                    checked = selectedPreset != CaptionPreset.OFF,
                    onCheckedChange = { enabled ->
                        onSelectPreset(if (enabled) CaptionPreset.CLEAN else CaptionPreset.OFF)
                    },
                )
            }

            val captionsList = studio.plan?.captions.orEmpty()
            val translationCount = captionTranslations.size
            var showBilingualEditor by remember { mutableStateOf(false) }
            var draftTranslationsText by remember(captionTranslations, captionsList.size) {
                val initial = captionsList.joinToString("\n") { cue ->
                    captionTranslations[cue.index] ?: cue.secondaryText.orEmpty()
                }
                mutableStateOf(initial)
            }
            DsSectionHeader("双语字幕与出海配音")
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = "显示双语副字幕",
                    checked = showBilingualCaptions,
                    onCheckedChange = onToggleBilingualCaptions,
                )
                SheetRowDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                        .dsRowPressHighlight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { showBilingualEditor = !showBilingualEditor }
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (translationCount > 0) "编辑双语译文（已配 $translationCount/${captionsList.size} 条）" else "录入双语译文",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "按行粘贴译文自动对齐字幕，或直接让智能体自动翻译",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = if (showBilingualEditor) "收起" else "展开",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (showBilingualEditor) {
                    SheetRowDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsTextField(
                            value = draftTranslationsText,
                            onValueChange = { draftTranslationsText = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = false,
                            minLines = 3,
                            maxLines = 6,
                            label = "每行对应一条字幕的译文（共 ${captionsList.size} 条）",
                            placeholder = "第 1 行对应第 1 条字幕，依次类推…",
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsButton(
                                text = "应用双语译文",
                                onClick = {
                                    val parsed = draftTranslationsText
                                        .lines()
                                        .mapIndexedNotNull { idx, raw ->
                                            val cleaned = raw.trim()
                                            if (cleaned.isNotEmpty()) (idx + 1) to cleaned else null
                                        }
                                        .toMap()
                                    onSaveCaptionTranslations(parsed)
                                    showBilingualEditor = false
                                },
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.weight(1f),
                            )
                            if (translationCount > 0) {
                                DsButton(
                                    text = "清空",
                                    onClick = {
                                        draftTranslationsText = ""
                                        onClearCaptionTranslations()
                                    },
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                        }
                    }
                }
                if (translationCount > 0) {
                    SheetRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                            .dsRowPressHighlight()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onOpenBilingualDubbing,
                            )
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "用当前译文生成外语配音",
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "自动带入译文到配音面板，配合人声分离可保留原 BGM 出海",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "去配音",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            DsSectionHeader("本地字体库")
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
                            enabled = !isImportingFont,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onImportFont,
                        )
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "＋ 导入本地字体",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "支持 .ttf / .otf / .ttc，导入后离线永久可用",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isImportingFont) {
                        DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                    }
                }

                SheetRowDivider()
                FontOptionRow(
                    title = "系统默认粗黑",
                    subtitle = "内置默认",
                    sampleFamily = null,
                    selected = selectedFontId.isNullOrBlank(),
                    onSelect = { onSelectFont(null) },
                    onDelete = null,
                )

                importedFonts.forEach { font ->
                    SheetRowDivider()
                    val family = remember(font.fontId, font.filePath) {
                        VideoFontLibrary.resolveTypeface(context, font.fontId)?.let { FontFamily(it) }
                    }
                    FontOptionRow(
                        title = font.displayName,
                        subtitle = formatFontSize(font.sizeBytes),
                        sampleFamily = family,
                        selected = selectedFontId == font.fontId,
                        onSelect = { onSelectFont(font.fontId) },
                        onDelete = { onDeleteFont(font.fontId) },
                    )
                }

                SheetRowDivider()
                UniformToggleRow(
                    title = "同时应用于标题与贴字卡片",
                    checked = applyFontToTitles,
                    onCheckedChange = onToggleApplyFontToTitles,
                )
            }
        }
    }
}

@Composable
private fun FontOptionRow(
    title: String,
    subtitle: String,
    sampleFamily: FontFamily?,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
            .dsRowPressHighlight()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onSelect,
            )
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "短视频口播预览 Abc 123",
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = sampleFamily ?: FontFamily.Default,
                    fontWeight = FontWeight.Bold,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onDelete != null) {
            DsButton(
                text = "删除",
                onClick = onDelete,
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
            )
        }
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .border(
                    width = 1.8.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    shape = CircleShape,
                )
                .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onPrimary),
                )
            }
        }
    }
}

@Composable
private fun ColorSwatchDot(
    hex: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val swatchColor = remember(hex) {
        runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(Color.Black)
    }
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .border(
                width = if (selected) 2.5.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape = CircleShape,
            )
            .padding(2.dp)
            .clip(CircleShape)
            .background(swatchColor)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
    )
}

private fun formatFontSize(bytes: Long): String {
    if (bytes <= 0L) return "本地字体"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 0.1) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}
