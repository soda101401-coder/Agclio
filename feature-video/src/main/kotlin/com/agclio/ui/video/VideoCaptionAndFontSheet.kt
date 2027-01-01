package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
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
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import java.util.Locale

private val CAPTION_BG_SWATCHES = listOf(
    "#000000" to "#FFFFFF",
    "#FFFFFF" to "#111215",
    "#FFD166" to "#111215",
    "#D93829" to "#FFFFFF",
    "#1B3A5C" to "#FFFFFF",
)

private val CAPTION_TEXT_SWATCHES = listOf(
    "#FFFFFF",
    "#111215",
    "#FFD166",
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
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_caption_title), onDone = dismiss)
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
            DsSectionHeader(stringResource(R.string.video_caption_bg_style))
            UniformOptionGrid(
                options = listOf(
                    CaptionBackgroundStyle.NONE to stringResource(R.string.video_studio_caption_bg_none),
                    CaptionBackgroundStyle.GRADIENT_FADE to stringResource(R.string.video_studio_caption_bg_gradient),
                    CaptionBackgroundStyle.PER_LINE to stringResource(R.string.video_studio_caption_bg_per_line),
                    CaptionBackgroundStyle.BLOCK to stringResource(R.string.video_studio_caption_bg_block),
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
                                text = stringResource(R.string.video_caption_bg_color),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val bgIsCustom = CAPTION_BG_SWATCHES.none { it.first.equals(bg.color, ignoreCase = true) }
                                if (bgIsCustom) {
                                    ColorSwatchDot(hex = bg.color, selected = true, onClick = {})
                                }
                                CAPTION_BG_SWATCHES.forEach { (hex, autoText) ->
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
                            text = stringResource(R.string.video_caption_text_color),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val textIsCustom = CAPTION_TEXT_SWATCHES.none { it.equals(effectiveStyle.textColor, ignoreCase = true) }
                            if (textIsCustom) {
                                ColorSwatchDot(hex = effectiveStyle.textColor, selected = true, onClick = {})
                            }
                            CAPTION_TEXT_SWATCHES.forEach { hex ->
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
                                text = stringResource(R.string.video_caption_bg_opacity),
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
                    title = stringResource(R.string.video_caption_outline),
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
                            text = stringResource(R.string.video_caption_outline_color),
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
                        label = stringResource(R.string.video_caption_outline_width),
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
                    title = stringResource(R.string.video_caption_soft_fade),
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
                        label = stringResource(R.string.video_caption_fade_duration),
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
                    title = stringResource(R.string.video_caption_karaoke),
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
                            text = stringResource(R.string.video_caption_highlight_color),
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
                        title = stringResource(R.string.video_caption_pop_active_word),
                        checked = effectiveStyle.wordPop,
                        onCheckedChange = { enabled ->
                            onUpdateCaptionStyle(effectiveStyle.copy(wordPop = enabled))
                        },
                    )
                }
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_caption_show),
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
            DsSectionHeader(stringResource(R.string.video_caption_bilingual_section))
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = stringResource(R.string.video_caption_show_bilingual),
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
                            text = if (translationCount > 0) stringResource(R.string.video_caption_edit_bilingual_count, translationCount, captionsList.size) else stringResource(R.string.video_caption_add_bilingual),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.video_caption_bilingual_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = if (showBilingualEditor) stringResource(R.string.video_caption_collapse) else stringResource(R.string.video_caption_expand),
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
                            label = stringResource(R.string.video_caption_bilingual_input_label, captionsList.size),
                            placeholder = stringResource(R.string.video_caption_bilingual_input_placeholder),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsButton(
                                text = stringResource(R.string.video_caption_apply_bilingual),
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
                                    text = stringResource(R.string.video_caption_clear),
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
                                text = stringResource(R.string.video_caption_dub_from_bilingual),
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = stringResource(R.string.video_caption_dub_from_bilingual_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = stringResource(R.string.video_caption_go_voiceover),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            DsSectionHeader(stringResource(R.string.video_caption_local_fonts_section))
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
                            text = stringResource(R.string.video_caption_import_font),
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = stringResource(R.string.video_caption_import_font_hint),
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
                    title = stringResource(R.string.video_caption_system_bold_font),
                    subtitle = stringResource(R.string.video_caption_builtin_default),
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
                        subtitle = formatFontSize(font.sizeBytes, stringResource(R.string.video_caption_local_font)),
                        sampleFamily = family,
                        selected = selectedFontId == font.fontId,
                        onSelect = { onSelectFont(font.fontId) },
                        onDelete = { onDeleteFont(font.fontId) },
                    )
                }

                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_caption_apply_to_titles),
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
                text = stringResource(R.string.video_caption_font_preview_sample),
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
                text = stringResource(R.string.video_bgm_delete),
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

private fun formatFontSize(bytes: Long, fallback: String): String {
    if (bytes <= 0L) return fallback
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 0.1) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}
