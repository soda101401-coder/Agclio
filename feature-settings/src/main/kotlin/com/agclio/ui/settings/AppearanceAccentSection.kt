@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.BuiltInThemes
import com.agclio.theme.DefaultAccentSeedPresets
import com.agclio.theme.META_BLUE_ACCENT_SEED
import com.agclio.theme.SlidingSelectorColorStyle
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.ThemeColorStyle
import com.agclio.theme.ThemeManager
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsModalDialog
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlider
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsRadialGridEnter
import com.agclio.ui.designsystem.dsReadableForeground
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Accent seed palette, HSV + HEX custom color modal, and 4-way [ThemeColorStyle] selector.
 */
@Composable
internal fun AppearanceAccentSection(
    defaultColor: Color,
    cardBg: Color,
    modifier: Modifier = Modifier
) {
    val manager = ThemeManager
    val dark = isAppInDarkTheme()
    val base = manager.themeFor(dark)
    val neutral = BuiltInThemes.neutral(dark)
    val selectedSeed = manager.customAccentArgb
    val presets = manager.customAccentPresets
    val colorStyle = manager.colorStyle
    val canReset = base.id == neutral.id || selectedSeed != null ||
        colorStyle != ThemeColorStyle.VIVID ||
        presets != DefaultAccentSeedPresets
    val hasCustomPresets = presets.any { it !in DefaultAccentSeedPresets }
    var showCustomColorDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        DsSectionHeader(
            title = stringResource(R.string.prism_section_accent_color),
            leadingIcon = DsRoundedIcons.Palette,
            trailingAction = if (canReset) {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.prism_accent_reset),
                        onClick = manager::resetAccentColors
                    )
                }
            } else null
        )

        DsGroupedCard(
            containerColor = cardBg
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                AccentPalette(
                    selectedSeed = selectedSeed ?: META_BLUE_ACCENT_SEED.takeIf { base.id == BuiltInThemes.default(dark).id },
                    defaultColor = if (base.builtIn) manager.baseSchemeOf(neutral).primary else defaultColor,
                    defaultLabel = stringResource(if (base.builtIn) R.string.prism_accent_neutral else R.string.prism_accent_system),
                    presets = presets,
                    onSelectSeed = { seed ->
                        when {
                            base.builtIn && seed == null -> manager.selectBuiltInAccent(neutral = true)
                            base.builtIn && seed == META_BLUE_ACCENT_SEED && colorStyle == ThemeColorStyle.VIVID ->
                                manager.selectBuiltInAccent(neutral = false)
                            else -> manager.updateCustomAccentArgb(seed)
                        }
                    },
                    onRemovePreset = { manager.removeCustomAccentPreset(it) },
                    onAddCustomClick = { showCustomColorDialog = true }
                )

                if (colorStyle == ThemeColorStyle.MONOCHROME) {
                    Text(
                        text = stringResource(R.string.prism_accent_monochrome_tip),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (hasCustomPresets) {
                    Text(
                        text = stringResource(R.string.prism_accent_delete_tip),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)

            val vividLabel = stringResource(R.string.prism_color_style_vivid)
            val tintedLabel = stringResource(R.string.prism_color_style_tinted)
            val softLabel = stringResource(R.string.prism_color_style_soft)
            val monochromeLabel = stringResource(R.string.prism_color_style_monochrome)
            val styleOptions = remember(vividLabel, tintedLabel, softLabel, monochromeLabel) {
                listOf(
                    DsSegmentOption(ThemeColorStyle.VIVID, vividLabel),
                    DsSegmentOption(ThemeColorStyle.TINTED, tintedLabel),
                    DsSegmentOption(ThemeColorStyle.SOFT, softLabel),
                    DsSegmentOption(ThemeColorStyle.MONOCHROME, monochromeLabel)
                )
            }
            DsOptionRow(
                title = stringResource(R.string.prism_color_style_title),
                options = styleOptions,
                selected = colorStyle,
                onSelect = { manager.updateColorStyle(it) },
                modifier = Modifier.fillMaxWidth()
            )

            com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)

            val accentTintLabel = stringResource(R.string.prism_selector_style_accent_tint)
            val accentFillLabel = stringResource(R.string.prism_selector_style_accent_fill)
            val neutralLabel = stringResource(R.string.prism_selector_style_neutral)
            val selectorStyleOptions = remember(accentTintLabel, accentFillLabel, neutralLabel) {
                listOf(
                    DsSegmentOption(SlidingSelectorColorStyle.ACCENT_TINT, accentTintLabel),
                    DsSegmentOption(SlidingSelectorColorStyle.ACCENT_FILL, accentFillLabel),
                    DsSegmentOption(SlidingSelectorColorStyle.NEUTRAL, neutralLabel)
                )
            }
            DsOptionRow(
                title = stringResource(R.string.prism_selector_style_title),
                subtitle = stringResource(
                    when (manager.slidingSelectorColorStyle) {
                        SlidingSelectorColorStyle.ACCENT_TINT -> R.string.prism_selector_style_accent_tint_desc
                        SlidingSelectorColorStyle.ACCENT_FILL -> R.string.prism_selector_style_accent_fill_desc
                        SlidingSelectorColorStyle.NEUTRAL -> R.string.prism_selector_style_neutral_desc
                    }
                ),
                options = selectorStyleOptions,
                selected = manager.slidingSelectorColorStyle,
                onSelect = { manager.updateSlidingSelectorColorStyle(it) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    if (showCustomColorDialog) {
        val fallbackArgb = selectedSeed ?: (defaultColor.toArgb().toLong() and 0xFFFFFFFFL)
        CustomAccentColorModal(
            initialArgb = fallbackArgb,
            onDismiss = { showCustomColorDialog = false },
            onApply = { argb ->
                manager.addCustomAccentPreset(argb)
                manager.updateCustomAccentArgb(argb)
                showCustomColorDialog = false
            }
        )
    }
}

@Composable
private fun AccentPalette(
    selectedSeed: Long?,
    defaultColor: Color,
    defaultLabel: String,
    presets: List<Long>,
    onSelectSeed: (Long?) -> Unit,
    onRemovePreset: (Long) -> Unit,
    onAddCustomClick: () -> Unit
) {
    val touchSize = AgclioDesign.sizes.touchTarget
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val spacing = AgclioDesign.spacing.xs
        val columns = ((maxWidth + spacing) / (touchSize + spacing)).toInt().coerceAtLeast(1)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            val totalSwatches = presets.size + 2
            AccentSwatch(
                color = defaultColor,
                label = defaultLabel,
                isSelected = selectedSeed == null,
                onClick = { onSelectSeed(null) },
                modifier = Modifier.dsRadialGridEnter(index = 0, columns = columns, totalCount = totalSwatches),
            )
            presets.forEachIndexed { idx, argb ->
                AccentSwatch(
                    color = Color(argb),
                    label = formatAccentHex(argb),
                    isSelected = selectedSeed == argb,
                    onClick = { onSelectSeed(argb) },
                    onLongClick = if (argb !in DefaultAccentSeedPresets) {
                        { onRemovePreset(argb) }
                    } else null,
                    modifier = Modifier.dsRadialGridEnter(index = idx + 1, columns = columns, totalCount = totalSwatches),
                )
            }
            DsIconButton(
                icon = DsRoundedIcons.Add,
                label = stringResource(R.string.prism_accent_custom_btn),
                onClick = onAddCustomClick,
                modifier = Modifier
                    .size(touchSize)
                    .dsRadialGridEnter(index = presets.size + 1, columns = columns, totalCount = totalSwatches),
            )
        }
    }
}

@Composable
private fun AccentSwatch(
    color: Color,
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val ringColor = dsReadableForeground(
        MaterialTheme.colorScheme.surface,
        color,
        minimum = 3f
    )
    Box(
        modifier = modifier
            .size(AgclioDesign.sizes.touchTarget)
            .clip(CircleShape)
            .semantics {
                contentDescription = label
                selected = isSelected
            }
            .combinedClickable(role = Role.RadioButton, onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center
    ) {
        if (isSelected) {
            Box(
                Modifier.size(42.dp)
                    .border(AgclioDesign.borders.strong, ringColor, CircleShape)
            )
        }
        Box(
            modifier = Modifier.size(34.dp).background(color, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (isSelected) {
                Icon(
                    imageVector = DsRoundedIcons.Check,
                    contentDescription = null,
                    tint = dsReadableForeground(color, MaterialTheme.colorScheme.onPrimary),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun CustomAccentColorModal(
    initialArgb: Long,
    onDismiss: () -> Unit,
    onApply: (Long) -> Unit
) {
    val initialHsv = remember(initialArgb) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialArgb.toInt(), it) }
    }
    var hue by remember(initialArgb) { mutableFloatStateOf(initialHsv[0]) }
    var saturation by remember(initialArgb) { mutableFloatStateOf(initialHsv[1]) }
    var brightness by remember(initialArgb) { mutableFloatStateOf(initialHsv[2]) }
    var hexInput by remember(initialArgb) { mutableStateOf(formatAccentHex(initialArgb)) }

    val currentArgb = remember(hue, saturation, brightness) {
        android.graphics.Color.HSVToColor(floatArrayOf(hue, saturation, brightness)).toLong() and 0xFFFFFFFFL
    }
    val parsedHex = remember(hexInput) { parseAccentHex(hexInput) }
    val previewArgb = parsedHex ?: currentArgb
    val previewColor = Color(previewArgb)
    val previewTextColor = dsReadableForeground(previewColor, MaterialTheme.colorScheme.onPrimary)

    DsModalDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Text(
                text = stringResource(R.string.prism_accent_custom_title),
                style = AgclioDesign.typography.pageTitle
            )

            // Live color preview pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(previewColor)
                    .padding(
                        horizontal = AgclioDesign.spacing.lg,
                        vertical = AgclioDesign.spacing.md
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formatAccentHex(previewArgb),
                    style = AgclioDesign.typography.codeInline.copy(fontWeight = FontWeight.SemiBold),
                    color = previewTextColor
                )
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(previewTextColor.copy(alpha = 0.25f))
                )
            }

            // Hue slider
            HsvSliderRow(
                label = "H",
                accessibilityLabel = stringResource(R.string.prism_accent_custom_hue),
                valueText = "${hue.toInt()}°",
                value = hue,
                valueRange = 0f..360f,
                trackColors = (0..6).map { Color.hsv((it % 6) * 60f, 1f, 1f) },
                onValueChange = { next ->
                    hue = next
                    val updated = android.graphics.Color.HSVToColor(
                        floatArrayOf(next, saturation, brightness)
                    ).toLong() and 0xFFFFFFFFL
                    hexInput = formatAccentHex(updated)
                }
            )

            // Saturation slider
            HsvSliderRow(
                label = "S",
                accessibilityLabel = stringResource(R.string.prism_accent_custom_saturation),
                valueText = "${(saturation * 100).toInt()}%",
                value = saturation,
                valueRange = 0f..1f,
                trackColors = listOf(Color.hsv(hue, 0f, brightness), Color.hsv(hue, 1f, brightness)),
                onValueChange = { next ->
                    saturation = next
                    val updated = android.graphics.Color.HSVToColor(
                        floatArrayOf(hue, next, brightness)
                    ).toLong() and 0xFFFFFFFFL
                    hexInput = formatAccentHex(updated)
                }
            )

            // Brightness slider
            HsvSliderRow(
                label = "V",
                accessibilityLabel = stringResource(R.string.prism_accent_custom_brightness),
                valueText = "${(brightness * 100).toInt()}%",
                value = brightness,
                valueRange = 0f..1f,
                trackColors = listOf(Color.Black, Color.hsv(hue, saturation, 1f)),
                onValueChange = { next ->
                    brightness = next
                    val updated = android.graphics.Color.HSVToColor(
                        floatArrayOf(hue, saturation, next)
                    ).toLong() and 0xFFFFFFFFL
                    hexInput = formatAccentHex(updated)
                }
            )

            // HEX input field
            DsTextField(
                value = hexInput,
                onValueChange = { raw ->
                    hexInput = raw
                    parseAccentHex(raw)?.let { argb ->
                        val hsv = FloatArray(3)
                        android.graphics.Color.colorToHSV(argb.toInt(), hsv)
                        hue = hsv[0]
                        saturation = hsv[1]
                        brightness = hsv[2]
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.prism_accent_custom_hex_label),
                placeholder = "#RRGGBB",
                isError = parsedHex == null,
                leadingIcon = {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(previewColor)
                    )
                }
            )

            DsActionPair(
                secondaryLabel = stringResource(R.string.prism_accent_custom_cancel),
                primaryLabel = stringResource(R.string.prism_accent_custom_apply),
                onSecondary = onDismiss,
                onPrimary = { parsedHex?.let(onApply) },
                primaryEnabled = parsedHex != null,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun HsvSliderRow(
    label: String,
    accessibilityLabel: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    trackColors: List<Color>,
    onValueChange: (Float) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = valueText,
                style = AgclioDesign.typography.codeInline,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        DsSlider(
            value = value,
            accessibilityLabel = accessibilityLabel,
            onValueChange = onValueChange,
            valueRange = valueRange,
            trackBrush = Brush.horizontalGradient(trackColors),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun formatAccentHex(argb: Long): String {
    val rgb = (argb and 0xFFFFFFL).toInt()
    return String.format(Locale.US, "#%06X", rgb)
}

private fun parseAccentHex(input: String): Long? {
    val cleaned = input.trim().removePrefix("#")
    if (cleaned.length != 6 || cleaned.any { it.digitToIntOrNull(16) == null }) return null
    val rgb = cleaned.toLongOrNull(16) ?: return null
    return 0xFF000000L or rgb
}
