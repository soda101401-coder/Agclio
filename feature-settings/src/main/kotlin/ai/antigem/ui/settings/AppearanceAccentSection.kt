@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.DefaultAccentSeedPresets
import ai.antigem.theme.ThemeColorStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsReadableForeground
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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

/**
 * Accent seed swatch bar, HSV + HEX custom color modal, and 4-way [ThemeColorStyle] selector.
 */
@Composable
internal fun AppearanceAccentSection(
    cardBg: Color,
    modifier: Modifier = Modifier
) {
    val manager = ThemeManager
    val selectedSeed = manager.customAccentArgb
    val presets = manager.customAccentPresets
    val colorStyle = manager.colorStyle
    val canReset = selectedSeed != null ||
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
            trailingAction = if (canReset) {
                {
                    Text(
                        text = stringResource(R.string.prism_accent_reset),
                        style = AgclioDesign.typography.sectionTitle,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable(role = Role.Button) { manager.resetAccentColors() }
                            .padding(
                                horizontal = AgclioDesign.spacing.sm,
                                vertical = AgclioDesign.spacing.xs
                            )
                    )
                }
            } else {
                null
            }
        )

        DsGroupedCard(
            containerColor = cardBg,
            contentPadding = PaddingValues(AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            AccentSwatchRow(
                selectedSeed = if (colorStyle == ThemeColorStyle.MONOCHROME) null else selectedSeed,
                presets = presets,
                onSelectSeed = { manager.updateCustomAccentArgb(it) },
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

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.prism_color_style_title),
                    style = AgclioDesign.typography.rowTitle
                )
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
                DsSlidingSelector(
                    options = styleOptions,
                    selected = colorStyle,
                    onSelect = { manager.updateColorStyle(it) },
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.HighContrast,
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Standard,
                    itemContentPadding = PaddingValues(
                        horizontal = 2.dp,
                        vertical = DsSlidingSelectorSize.Standard.verticalPadding
                    )
                )
            }
        }
    }

    if (showCustomColorDialog) {
        val fallbackArgb = selectedSeed
            ?: DefaultAccentSeedPresets.firstOrNull()
            ?: (MaterialTheme.colorScheme.primary.toArgb().toLong() and 0xFFFFFFFFL)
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
private fun AccentSwatchRow(
    selectedSeed: Long?,
    presets: List<Long>,
    onSelectSeed: (Long?) -> Unit,
    onRemovePreset: (Long) -> Unit,
    onAddCustomClick: () -> Unit
) {
    val systemLabel = stringResource(R.string.prism_accent_system)
    val addLabel = stringResource(R.string.prism_accent_custom_btn)
    val rainbowColors = remember {
        val seeds = DefaultAccentSeedPresets.take(4).map { Color(it) }
        if (seeds.size >= 2) seeds + seeds.first() else emptyList()
    }
    val fallbackBrush = Brush.sweepGradient(
        listOf(
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.secondary,
            MaterialTheme.colorScheme.tertiary,
            MaterialTheme.colorScheme.primary
        )
    )
    val systemBrush = if (rainbowColors.size >= 2) Brush.sweepGradient(rainbowColors) else fallbackBrush

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // System / default rainbow swatch
        val systemSelected = selectedSeed == null
        Box(
            modifier = Modifier
                .size(40.dp)
                .semantics {
                    contentDescription = systemLabel
                    selected = systemSelected
                }
                .then(
                    if (systemSelected) {
                        Modifier.border(
                            width = AgclioDesign.borders.strong,
                            color = MaterialTheme.colorScheme.onSurface,
                            shape = CircleShape
                        )
                    } else {
                        Modifier
                    }
                )
                .padding(3.dp)
                .clip(CircleShape)
                .background(systemBrush)
                .clickable(role = Role.RadioButton) { onSelectSeed(null) },
            contentAlignment = Alignment.Center
        ) {
            if (systemSelected) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }

        // Preset & user-added swatches
        presets.forEach { argb ->
            val swatchColor = Color(argb)
            val isSelected = selectedSeed == argb
            val removable = argb !in DefaultAccentSeedPresets
            val checkTint = dsReadableForeground(swatchColor, MaterialTheme.colorScheme.onPrimary)
            val hexLabel = formatAccentHex(argb)
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .semantics {
                        contentDescription = hexLabel
                        selected = isSelected
                    }
                    .then(
                        if (isSelected) {
                            Modifier.border(
                                width = AgclioDesign.borders.strong,
                                color = MaterialTheme.colorScheme.onSurface,
                                shape = CircleShape
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(3.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .combinedClickable(
                        role = Role.RadioButton,
                        onClick = { onSelectSeed(argb) },
                        onLongClick = if (removable) {
                            { onRemovePreset(argb) }
                        } else {
                            null
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = DsRoundedIcons.Check,
                        contentDescription = null,
                        tint = checkTint,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        // "+" button to add a custom accent seed
        Box(
            modifier = Modifier
                .size(40.dp)
                .padding(3.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .border(
                    width = AgclioDesign.borders.thin,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = CircleShape
                )
                .clickable(role = Role.Button, onClick = onAddCustomClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = DsRoundedIcons.Add,
                contentDescription = addLabel,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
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
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun formatAccentHex(argb: Long): String {
    val rgb = (argb and 0xFFFFFFL).toInt()
    return String.format("#%06X", rgb)
}

private fun parseAccentHex(input: String): Long? {
    val cleaned = input.trim().removePrefix("#")
    if (cleaned.length != 6) return null
    val rgb = cleaned.toLongOrNull(16) ?: return null
    return 0xFF000000L or rgb
}
