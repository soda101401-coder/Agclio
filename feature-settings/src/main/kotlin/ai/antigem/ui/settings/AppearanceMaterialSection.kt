package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSpacedColumn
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import kotlin.math.roundToInt

@Composable
internal fun AppearanceMaterialSection(cardBg: Color) {
    val manager = ThemeManager
    DsSectionHeader(stringResource(R.string.agclio_material_title))
    val blur = manager.glassBlurRadius
    var slidingPreviewTab by rememberSaveable { mutableStateOf(1) }
    val rowCount = when (manager.glassMaterialStyle) {
        GlassMaterialStyle.SOLID -> 2
        GlassMaterialStyle.FROSTED -> 4
        GlassMaterialStyle.LIQUID_GLASS -> 2
    }
    DsSettingsGroup(rowCount, containerColor = cardBg) { index ->
        when (index) {
            0 -> {
                val materialStyleOptions = listOf(
                    GlassMaterialStyle.SOLID to stringResource(R.string.agclio_material_solid),
                    GlassMaterialStyle.FROSTED to stringResource(R.string.agclio_material_frosted),
                    GlassMaterialStyle.LIQUID_GLASS to stringResource(R.string.agclio_material_liquid)
                ).map { (v, l) -> DsSegmentOption(v, l) }
                DsOptionRow(
                    title = stringResource(R.string.agclio_material_title),
                    subtitle = stringResource(when (manager.glassMaterialStyle) {
                        GlassMaterialStyle.SOLID -> R.string.agclio_material_solid_detail
                        GlassMaterialStyle.FROSTED -> R.string.agclio_material_frosted_detail
                        GlassMaterialStyle.LIQUID_GLASS -> R.string.agclio_material_liquid_detail
                    }),
                    options = materialStyleOptions,
                    selected = manager.glassMaterialStyle,
                    onSelect = { manager.updateGlassMaterialStyle(it) }
                )
            }
            1 -> DsSpacedColumn(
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
            2 -> AppearanceInlineControl(
                title = stringResource(R.string.agclio_material_blur),
                value = stringResource(R.string.agclio_material_strength, blur)
            ) {
                DsSlider(
                    value = blur.toFloat(),
                    onValueChange = { manager.updateGlassRadius(it.roundToInt(), persist = false) },
                    onValueChangeFinished = { manager.persistMaterialSettings() },
                    valueRange = 2f..28f,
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
