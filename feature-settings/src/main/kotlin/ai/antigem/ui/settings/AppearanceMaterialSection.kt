package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSpacedColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource

@Composable
internal fun AppearanceMaterialSection(cardBg: Color) {
    val manager = ThemeManager
    DsSectionHeader(stringResource(R.string.agclio_material_title))
    DsSettingsGroup(2, containerColor = cardBg) { index ->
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
            else -> {
                val motionBouncyLabel = stringResource(R.string.agclio_popup_motion_bouncy)
                val motionJellyLabel = stringResource(R.string.agclio_popup_motion_jelly)
                val popupMotionOptions = remember(motionBouncyLabel, motionJellyLabel) {
                    listOf(
                        DsSegmentOption(PopupMotionStyle.BOUNCY, motionBouncyLabel),
                        DsSegmentOption(PopupMotionStyle.JELLY, motionJellyLabel)
                    )
                }
                DsOptionRow(
                    title = stringResource(R.string.agclio_popup_motion_title),
                    subtitle = when (manager.popupMotionStyle) {
                        PopupMotionStyle.CRISP, PopupMotionStyle.BOUNCY -> stringResource(R.string.agclio_popup_motion_bouncy_detail)
                        PopupMotionStyle.JELLY -> stringResource(R.string.agclio_popup_motion_jelly_detail)
                    },
                    options = popupMotionOptions,
                    selected = manager.popupMotionStyle,
                    onSelect = { manager.updatePopupMotionStyle(it) }
                )
            }
        }
    }
}
