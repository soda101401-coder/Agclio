package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.SlidingGlassStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun AppearanceMaterialSection(cardBg: Color) {
    val manager = ThemeManager
    DsSectionHeader(stringResource(R.string.agclio_material_title))
    val isLiquidGlass = manager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    val blur = manager.glassBlurRadius
    val plusNotice = stringResource(R.string.agclio_material_liquid_plus_toast)
    var slidingPreviewTab by rememberSaveable { mutableStateOf(1) }
    val rowCount = when (manager.glassMaterialStyle) {
        GlassMaterialStyle.SOLID -> 2
        GlassMaterialStyle.FROSTED -> 4
        GlassMaterialStyle.LIQUID_GLASS -> 8
    }
    DsSettingsGroup(rowCount, containerColor = cardBg) { index ->
        when {
            index == 0 -> DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalSpacing = AgclioDesign.spacing.sm
            ) {
                val materialStyleOptions = listOf(
                    DsSegmentOption(GlassMaterialStyle.SOLID, stringResource(R.string.agclio_material_solid)),
                    DsSegmentOption(GlassMaterialStyle.FROSTED, stringResource(R.string.agclio_material_frosted)),
                    DsSegmentOption(GlassMaterialStyle.LIQUID_GLASS, stringResource(R.string.agclio_material_liquid))
                )
                DsSlidingSelector(
                    options = materialStyleOptions,
                    selected = manager.glassMaterialStyle,
                    onSelect = { manager.updateGlassMaterialStyle(it) },
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.HighContrast,
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Standard
                )
                DsMorphingContent(
                    targetState = manager.glassMaterialStyle,
                    modifier = Modifier.fillMaxWidth(),
                    label = "appearance_glass_desc"
                ) { style ->
                    Text(
                        text = stringResource(when (style) {
                            GlassMaterialStyle.SOLID -> R.string.agclio_material_solid_detail
                            GlassMaterialStyle.FROSTED -> R.string.agclio_material_frosted_detail
                            GlassMaterialStyle.LIQUID_GLASS -> R.string.agclio_material_liquid_detail
                        }),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            isLiquidGlass && index == 1 -> DsSettingsRow(
                title = stringResource(R.string.agclio_material_liquid_plus),
                trailing = {
                    DsSwitch(
                        checked = manager.liquidGlassPlus,
                        onCheckedChange = { enabled ->
                            manager.updateLiquidGlassPlus(enabled)
                            if (enabled) {
                                AppToastHelper.showToast(plusNotice, ChatToastType.INFO)
                            }
                        }
                    )
                },
                onClick = {
                    val next = !manager.liquidGlassPlus
                    manager.updateLiquidGlassPlus(next)
                    if (next) {
                        AppToastHelper.showToast(plusNotice, ChatToastType.INFO)
                    }
                }
            )
            isLiquidGlass && index == 2 -> DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalSpacing = AgclioDesign.spacing.sm
            ) {
                val prismLabel = stringResource(R.string.agclio_sliding_glass_style_prism)
                val dropletLabel = stringResource(R.string.agclio_sliding_glass_style_droplet)
                val slidingStyleOptions = remember(prismLabel, dropletLabel) {
                    listOf(
                        DsSegmentOption(SlidingGlassStyle.PRISM, prismLabel),
                        DsSegmentOption(SlidingGlassStyle.DROPLET, dropletLabel)
                    )
                }
                Text(
                    text = stringResource(R.string.agclio_sliding_glass_style_title),
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                DsSlidingSelector(
                    options = slidingStyleOptions,
                    selected = manager.slidingGlassStyle,
                    onSelect = { manager.updateSlidingGlassStyle(it) },
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.HighContrast,
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Standard
                )
                DsMorphingContent(
                    targetState = manager.slidingGlassStyle,
                    modifier = Modifier.fillMaxWidth(),
                    label = "appearance_sliding_glass_style_desc"
                ) { style ->
                    Text(
                        text = when (style) {
                            SlidingGlassStyle.PRISM -> stringResource(R.string.agclio_sliding_glass_style_prism_detail)
                            SlidingGlassStyle.DROPLET -> stringResource(R.string.agclio_sliding_glass_style_droplet_detail)
                        },
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            index == (if (isLiquidGlass) 3 else 1) -> DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalSpacing = AgclioDesign.spacing.sm
            ) {
                Text(
                    text = stringResource(R.string.agclio_sliding_glass_preview_label),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val tab1 = stringResource(R.string.agclio_sliding_glass_preview_tab_1)
                val tab2 = stringResource(R.string.agclio_sliding_glass_preview_tab_2)
                val tab3 = stringResource(R.string.agclio_sliding_glass_preview_tab_3)
                val previewOptions = remember(tab1, tab2, tab3) {
                    listOf(
                        DsSegmentOption(0, tab1),
                        DsSegmentOption(1, tab2),
                        DsSegmentOption(2, tab3)
                    )
                }
                DsSlidingSelector(
                    options = previewOptions,
                    selected = slidingPreviewTab,
                    onSelect = { slidingPreviewTab = it },
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.Surface,
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Standard
                )
            }
            isLiquidGlass && index == 4 -> AppearanceInlineControl(
                title = stringResource(R.string.agclio_sliding_glass_refraction),
                value = "${manager.slidingGlassRefraction}%"
            ) {
                DsSlider(
                    value = manager.slidingGlassRefraction.toFloat(),
                    onValueChange = {
                        manager.updateSlidingGlassRefraction(it.roundToInt(), persist = false)
                    },
                    onValueChangeFinished = { manager.persistSlidingGlassTuning() },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            isLiquidGlass && index == 5 -> AppearanceInlineControl(
                title = stringResource(R.string.agclio_sliding_glass_dispersion),
                value = "${manager.slidingGlassDispersion}%"
            ) {
                DsSlider(
                    value = manager.slidingGlassDispersion.toFloat(),
                    onValueChange = {
                        manager.updateSlidingGlassDispersion(it.roundToInt(), persist = false)
                    },
                    onValueChangeFinished = { manager.persistSlidingGlassTuning() },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            isLiquidGlass && index == 6 -> AppearanceInlineControl(
                title = stringResource(R.string.agclio_sliding_glass_jelly),
                value = "${manager.slidingGlassJelly}%"
            ) {
                DsSlider(
                    value = manager.slidingGlassJelly.toFloat(),
                    onValueChange = {
                        manager.updateSlidingGlassJelly(it.roundToInt(), persist = false)
                    },
                    onValueChangeFinished = { manager.persistSlidingGlassTuning() },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            isLiquidGlass && index == 7 -> DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalSpacing = AgclioDesign.spacing.sm
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.agclio_sliding_glass_highlight),
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${manager.slidingGlassHighlight}%",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsSlider(
                    value = manager.slidingGlassHighlight.toFloat(),
                    onValueChange = {
                        manager.updateSlidingGlassHighlight(it.roundToInt(), persist = false)
                    },
                    onValueChangeFinished = { manager.persistSlidingGlassTuning() },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    DsButton(
                        text = stringResource(R.string.agclio_sliding_glass_reset),
                        onClick = { manager.resetSlidingGlassTuning() },
                        kind = DsButtonKind.SECONDARY,
                        minHeight = 32.dp
                    )
                }
            }
            index == 2 -> AppearanceInlineControl(
                title = stringResource(R.string.agclio_material_blur),
                value = stringResource(R.string.agclio_material_strength, blur)
            ) {
                DsSlider(
                    value = blur.toFloat(),
                    onValueChange = { manager.updateGlassRadius(it.roundToInt(), persist = false) },
                    onValueChangeFinished = { manager.persistMaterialSettings() },
                    valueRange = 2f..64f,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            else -> AppearanceInlineControl(
                title = stringResource(R.string.agclio_material_transparency),
                value = "${manager.cardTransparency}%"
            ) {
                DsSlider(
                    value = manager.cardTransparency.toFloat(),
                    onValueChange = { manager.updateCardTransparency(it.roundToInt(), persist = false) },
                    onValueChangeFinished = { manager.persistMaterialSettings() },
                    valueRange = 0f..60f,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
