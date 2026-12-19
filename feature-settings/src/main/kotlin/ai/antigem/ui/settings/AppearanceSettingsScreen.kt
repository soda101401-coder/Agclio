@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.ChatDisplayPrefs
import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.data.preferences.ComposerGlowConfig
import ai.antigem.data.preferences.ComposerGlowPrefs
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.CapsuleSelectorStyle
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.SlidingGlassStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.derivePrismColorScheme
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.LocalChatVisualStyle
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.composerActiveBorderGlow
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsMiniScreenThumb
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPreviewChoice
import ai.antigem.ui.designsystem.DsPreviewChoiceGroup
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/**
 * Settings → Appearance: self-contained slice backed directly by [AuthPreferences]
 * and [ThemeManager]. Chat display preferences are shared with the active chat screen.
 */
@Composable
internal fun AppearanceSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    cardBorder: BorderStroke?
) {
    val chatFontScale by authPrefs.chatFontScale.collectAsStateWithLifecycle(initialValue = 1.0f)
    val initialThemeMode = remember(authPrefs) { authPrefs.getThemeModeSync() }
    val themeMode by authPrefs.themeMode.collectAsStateWithLifecycle(initialValue = initialThemeMode)

    AppearanceSubScreen(
        themeMode = themeMode,
        onSetThemeMode = { mode ->
            settingsWriteScope.launch { authPrefs.saveThemeMode(mode) }
        },
        chatFontScale = chatFontScale,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSetChatFontScale = { scale ->
            settingsWriteScope.launch { authPrefs.saveChatFontScale(scale) }
        }
    )
}

@Composable
private fun AppearanceSubScreen(
    themeMode: String,
    onSetThemeMode: (String) -> Unit,
    chatFontScale: Float,
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke?,
    onSetChatFontScale: (Float) -> Unit
) {
    val navCtx = LocalContext.current
    LaunchedEffect(navCtx) {
        ChatDisplayPrefs.init(navCtx)
        ComposerGlowPrefs.init(navCtx)
    }
    val glow by ComposerGlowPrefs.config.collectAsStateWithLifecycle()
    val manager = ThemeManager
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggle(id: String) {
        opened = if (opened == id) null else id
    }

    val normalizedThemeMode = when {
        themeMode.equals("LIGHT", ignoreCase = true) -> "LIGHT"
        themeMode.equals("DARK", ignoreCase = true) -> "DARK"
        else -> "SYSTEM"
    }

    val baseLightScheme = remember(manager.lightId, manager.customThemes) {
        manager.baseSchemeOf(manager.themeFor(false))
    }
    val baseDarkScheme = remember(manager.darkId, manager.customThemes) {
        manager.baseSchemeOf(manager.themeFor(true))
    }
    val lightPreviewScheme = remember(
        baseLightScheme,
        manager.customAccentArgb,
        manager.colorStyle
    ) {
        derivePrismColorScheme(
            baseScheme = baseLightScheme,
            seedArgb = manager.customAccentArgb,
            isDark = false,
            style = manager.colorStyle,
            pureBlack = false
        )
    }
    val standardDarkScheme = remember(
        baseDarkScheme,
        manager.customAccentArgb,
        manager.colorStyle
    ) {
        derivePrismColorScheme(
            baseScheme = baseDarkScheme,
            seedArgb = manager.customAccentArgb,
            isDark = true,
            style = manager.colorStyle,
            pureBlack = false
        )
    }
    val oledDarkScheme = remember(
        baseDarkScheme,
        manager.customAccentArgb,
        manager.colorStyle
    ) {
        derivePrismColorScheme(
            baseScheme = baseDarkScheme,
            seedArgb = manager.customAccentArgb,
            isDark = true,
            style = manager.colorStyle,
            pureBlack = true
        )
    }
    val activeDarkPreviewScheme = if (manager.pureBlackEnabled) oledDarkScheme else standardDarkScheme
    val isGlass = manager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS

    DsSettingsSubPage {
        // 1. Live interactive phone mockup preview
        AppearanceLivePreview(
            chatFontScale = chatFontScale,
            cardBg = cardBg
        )

        // 2. Theme Mode preview selector
        DsPreviewChoiceGroup(
            title = stringResource(R.string.settings_section_themes_title),
            choices = listOf(
                DsPreviewChoice(
                    value = "SYSTEM",
                    label = stringResource(R.string.review_ui_theme_system),
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = lightPreviewScheme.background,
                            cardColor = lightPreviewScheme.surfaceContainerLow,
                            accentColor = lightPreviewScheme.primary,
                            glassStyle = isGlass,
                            splitDarkSurface = activeDarkPreviewScheme.background,
                            splitDarkCard = activeDarkPreviewScheme.surfaceContainerLow,
                            splitDarkAccent = activeDarkPreviewScheme.primary
                        )
                    }
                ),
                DsPreviewChoice(
                    value = "LIGHT",
                    label = stringResource(R.string.review_ui_theme_light),
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = lightPreviewScheme.background,
                            cardColor = lightPreviewScheme.surfaceContainerLow,
                            accentColor = lightPreviewScheme.primary,
                            glassStyle = isGlass
                        )
                    }
                ),
                DsPreviewChoice(
                    value = "DARK",
                    label = stringResource(R.string.review_ui_theme_dark),
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = activeDarkPreviewScheme.background,
                            cardColor = activeDarkPreviewScheme.surfaceContainerLow,
                            accentColor = activeDarkPreviewScheme.primary,
                            glassStyle = isGlass
                        )
                    }
                )
            ),
            selected = normalizedThemeMode,
            onSelect = onSetThemeMode,
            cardBg = cardBg
        )

        // 3. Dark Surface preview selector (Standard vs Pure Black OLED)
        val isCurrentlyDark = isAppInDarkTheme()
        val oledSubtitle = if (isCurrentlyDark) {
            stringResource(R.string.prism_dark_surface_oled_desc)
        } else {
            stringResource(R.string.prism_dark_surface_light_mode_hint)
        }
        DsPreviewChoiceGroup(
            title = stringResource(R.string.prism_section_dark_surface),
            choices = listOf(
                DsPreviewChoice(
                    value = false,
                    label = stringResource(R.string.prism_dark_surface_standard),
                    subtitle = stringResource(R.string.prism_dark_surface_standard_desc),
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = standardDarkScheme.background,
                            cardColor = standardDarkScheme.surfaceContainerLow,
                            accentColor = standardDarkScheme.primary,
                            glassStyle = isGlass
                        )
                    }
                ),
                DsPreviewChoice(
                    value = true,
                    label = stringResource(R.string.prism_dark_surface_oled),
                    subtitle = oledSubtitle,
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = oledDarkScheme.background,
                            cardColor = oledDarkScheme.surfaceContainerLow,
                            accentColor = oledDarkScheme.primary,
                            glassStyle = isGlass
                        )
                    }
                )
            ),
            selected = manager.pureBlackEnabled,
            onSelect = { manager.updatePureBlackEnabled(it) },
            cardBg = cardBg
        )

        // 4. Accent Color & Color Style
        AppearanceAccentSection(cardBg = cardBg)

        // 5a. Interface Material
        DsSectionHeader(stringResource(R.string.agclio_material_title))
        val isLiquidGlass = manager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
        val blur = if (manager.frostedGlassEnabled) manager.glassBlurRadius else 0
        val plusNotice = stringResource(R.string.agclio_material_liquid_plus_toast)
        var slidingPreviewTab by rememberSaveable { mutableStateOf(1) }
        DsSettingsGroup(if (isLiquidGlass) 8 else 3, containerColor = cardBg) { index ->
            when {
                index == 0 -> DsSpacedColumn(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    verticalSpacing = AgclioDesign.spacing.sm
                ) {
                    val materialStyleOptions = listOf(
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
                    val glassDescKey = when {
                        isLiquidGlass -> 0
                        !manager.frostedGlassEnabled -> 1
                        else -> 2
                    }
                    DsMorphingContent(
                        targetState = glassDescKey,
                        modifier = Modifier.fillMaxWidth(),
                        label = "appearance_glass_desc"
                    ) { descKey ->
                        Text(
                            text = when (descKey) {
                                0 -> stringResource(R.string.agclio_material_liquid_detail)
                                1 -> stringResource(R.string.agclio_material_no_blur_detail)
                                else -> stringResource(R.string.agclio_material_frosted_detail)
                            },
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
                isLiquidGlass && index == 3 -> DsSpacedColumn(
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
                            manager.updateSlidingGlassRefraction(kotlin.math.round(it).toInt(), persist = false)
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
                            manager.updateSlidingGlassDispersion(kotlin.math.round(it).toInt(), persist = false)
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
                            manager.updateSlidingGlassJelly(kotlin.math.round(it).toInt(), persist = false)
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
                            manager.updateSlidingGlassHighlight(kotlin.math.round(it).toInt(), persist = false)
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
                index == 1 -> AppearanceInlineControl(
                    title = stringResource(R.string.agclio_material_blur),
                    value = stringResource(R.string.agclio_material_strength, blur)
                ) {
                    DsSlider(
                        value = blur.toFloat(),
                        onValueChange = { manager.updateMaterialBlur(kotlin.math.round(it).toInt(), persist = false) },
                        onValueChangeFinished = { manager.persistMaterialSettings() },
                        valueRange = 0f..64f,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                else -> AppearanceInlineControl(
                    title = stringResource(R.string.agclio_material_transparency),
                    value = "${manager.cardTransparency}%"
                ) {
                    DsSlider(
                        value = manager.cardTransparency.toFloat(),
                        onValueChange = { manager.updateCardTransparency(kotlin.math.round(it).toInt(), persist = false) },
                        onValueChangeFinished = { manager.persistMaterialSettings() },
                        valueRange = 0f..60f,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // 5b. Capsule Selector Style
        DsSectionHeader(stringResource(R.string.agclio_capsule_style_title))
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalSpacing = AgclioDesign.spacing.sm
            ) {
                val monochromeLabel = stringResource(R.string.agclio_capsule_style_monochrome)
                val softMistLabel = stringResource(R.string.agclio_capsule_style_soft_mist)
                val capsuleStyleOptions = remember(monochromeLabel, softMistLabel) {
                    listOf(
                        DsSegmentOption(CapsuleSelectorStyle.MONOCHROME, monochromeLabel),
                        DsSegmentOption(CapsuleSelectorStyle.SOFT_MIST, softMistLabel)
                    )
                }
                DsSlidingSelector(
                    options = capsuleStyleOptions,
                    selected = manager.capsuleSelectorStyle,
                    onSelect = { manager.updateCapsuleSelectorStyle(it) },
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.HighContrast,
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Standard
                )
                DsMorphingContent(
                    targetState = manager.capsuleSelectorStyle,
                    label = "capsule_style_detail"
                ) { style ->
                    Text(
                        text = if (style == CapsuleSelectorStyle.MONOCHROME) {
                            stringResource(R.string.agclio_capsule_style_monochrome_detail)
                        } else {
                            stringResource(R.string.agclio_capsule_style_soft_mist_detail)
                        },
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 5c. Popup & Card Motion
        DsSectionHeader(stringResource(R.string.agclio_popup_motion_title))
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalSpacing = AgclioDesign.spacing.sm
            ) {
                var motionPreviewOpen by remember { mutableStateOf(false) }
                val motionCrispLabel = stringResource(R.string.agclio_popup_motion_crisp)
                val motionBouncyLabel = stringResource(R.string.agclio_popup_motion_bouncy)
                val motionJellyLabel = stringResource(R.string.agclio_popup_motion_jelly)
                val popupMotionOptions = remember(motionCrispLabel, motionBouncyLabel, motionJellyLabel) {
                    listOf(
                        DsSegmentOption(PopupMotionStyle.CRISP, motionCrispLabel),
                        DsSegmentOption(PopupMotionStyle.BOUNCY, motionBouncyLabel),
                        DsSegmentOption(PopupMotionStyle.JELLY, motionJellyLabel)
                    )
                }
                DsSlidingSelector(
                    options = popupMotionOptions,
                    selected = manager.popupMotionStyle,
                    onSelect = { manager.updatePopupMotionStyle(it) },
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.HighContrast,
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Standard
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsMorphingContent(
                        targetState = manager.popupMotionStyle,
                        modifier = Modifier.weight(1f),
                        label = "appearance_popup_motion_desc"
                    ) { motionStyle ->
                        Text(
                            text = when (motionStyle) {
                                PopupMotionStyle.CRISP -> stringResource(R.string.agclio_popup_motion_crisp_detail)
                                PopupMotionStyle.BOUNCY -> stringResource(R.string.agclio_popup_motion_bouncy_detail)
                                PopupMotionStyle.JELLY -> stringResource(R.string.agclio_popup_motion_jelly_detail)
                            },
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Box {
                        DsButton(
                            text = stringResource(R.string.agclio_popup_motion_preview_button),
                            onClick = { motionPreviewOpen = !motionPreviewOpen },
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 32.dp,
                            modifier = Modifier.dsCollapseRebound(expanded = motionPreviewOpen)
                        )
                        DsAnchoredPopup(
                            expanded = motionPreviewOpen,
                            onDismissRequest = { motionPreviewOpen = false },
                            fitContent = true
                        ) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.agclio_popup_motion_preview_item_1)) },
                                onClick = { motionPreviewOpen = false }
                            )
                            DsActionItem(
                                text = { Text(stringResource(R.string.agclio_popup_motion_preview_item_2)) },
                                onClick = { motionPreviewOpen = false }
                            )
                            DsActionItem(
                                text = { Text(stringResource(R.string.agclio_popup_motion_preview_item_3)) },
                                onClick = { motionPreviewOpen = false }
                            )
                        }
                    }
                }
            }
        }

        // 6. List Icons & Transitions
        DsSectionHeader(stringResource(R.string.prism_section_icons_and_motion))
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.prism_filled_icons_title),
                    subtitle = stringResource(R.string.prism_filled_icons_subtitle),
                    trailing = {
                        DsSwitch(
                            checked = manager.filledPrefixIcons,
                            onCheckedChange = { manager.updateFilledPrefixIcons(it) }
                        )
                    },
                    onClick = { manager.updateFilledPrefixIcons(!manager.filledPrefixIcons) }
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.prism_theme_crossfade_title),
                    subtitle = stringResource(R.string.prism_theme_crossfade_subtitle),
                    trailing = {
                        DsSwitch(
                            checked = manager.themeCrossFadeEnabled,
                            onCheckedChange = { manager.updateThemeCrossFadeEnabled(it) }
                        )
                    },
                    onClick = { manager.updateThemeCrossFadeEnabled(!manager.themeCrossFadeEnabled) }
                )
            }
        }

        // 7. General & Chat Display
        DsSectionHeader(stringResource(R.string.agclio_ui_general))
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> AppearanceInlineControl(stringResource(R.string.agclio_language_title)) {
                    val localeManager = remember(navCtx) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            navCtx.getSystemService(LocaleManager::class.java)
                        } else {
                            null
                        }
                    }
                    fun appliedLanguage(): String = when (localeManager?.applicationLocales?.get(0)?.language) {
                        "zh" -> "zh-Hans"
                        "en" -> "en"
                        else -> "SYSTEM"
                    }
                    val configuration = LocalConfiguration.current
                    var selectedLanguage by remember(localeManager, configuration) { mutableStateOf(appliedLanguage()) }
                    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                        selectedLanguage = appliedLanguage()
                    }
                    val languageOptions = listOf(
                        "SYSTEM" to stringResource(R.string.agclio_language_system),
                        // Use autonyms so the choice is recognizable in either language.
                        "zh-Hans" to "简体中文",
                        "en" to "English"
                    )
                    val changeError = stringResource(R.string.agclio_language_change_failed)
                    SettingsSegments(languageOptions, selectedLanguage) { tag ->
                        if (tag != appliedLanguage()) {
                            runCatching {
                                checkNotNull(localeManager).applicationLocales = if (tag == "SYSTEM") {
                                    LocaleList.getEmptyLocaleList()
                                } else {
                                    LocaleList.forLanguageTags(tag)
                                }
                            }.onFailure {
                                AppToastHelper.showToast(changeError, ChatToastType.ERROR)
                            }
                        }
                        selectedLanguage = appliedLanguage()
                    }
                }
                1 -> {
                    var draftFontScale by remember(chatFontScale) { mutableStateOf(chatFontScale.coerceIn(0.75f, 1.60f)) }
                    AppearanceInlineControl(stringResource(R.string.agclio_ui_chat_font), "${kotlin.math.round(draftFontScale * 100f).toInt()}%") {
                        DsSlider(
                            value = draftFontScale,
                            onValueChange = { value ->
                                draftFontScale = (kotlin.math.round(value * 20f) / 20f).coerceIn(0.75f, 1.60f)
                            },
                            onValueChangeFinished = {
                                if (draftFontScale != chatFontScale) onSetChatFontScale(draftFontScale)
                            },
                            valueRange = 0.75f..1.60f,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (draftFontScale != 1.0f) {
                            DsJoinedActionPair(
                                first = DsAction(
                                    label = stringResource(R.string.settings_dialog_live_preview),
                                    onClick = { toggle("fontPreview") }
                                ),
                                second = DsAction(
                                    label = stringResource(R.string.agclio_ui_reset),
                                    onClick = {
                                        draftFontScale = 1.0f
                                        onSetChatFontScale(1.0f)
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            DsButton(
                                text = stringResource(R.string.settings_dialog_live_preview),
                                onClick = { toggle("fontPreview") },
                                kind = DsButtonKind.SECONDARY,
                                minHeight = 36.dp,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        DsExpandableContent(opened == "fontPreview") {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = AgclioDesign.spacing.sm),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(AgclioDesign.radii.lg))
                                            .background(dsSoftSelectedFill())
                                    ) {
                                        Text(
                                            stringResource(R.string.settings_dialog_how_does_agclio_connect_to_agy_hub),
                                            modifier = Modifier.padding(AgclioDesign.spacing.md),
                                            fontSize = (13 * draftFontScale).sp
                                        )
                                    }
                                }
                                Text(
                                    stringResource(R.string.settings_dialog_agclio_connects_via_grpc_web_to_stream),
                                    fontSize = (13 * draftFontScale).sp,
                                    lineHeight = (19 * draftFontScale).sp
                                )
                            }
                        }
                    }
                }
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_ui_chat))
        DsSettingsGroup(4, containerColor = cardBg) { index ->
            when (index) {
                0 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_running_glow)) {
                    ComposerGlowSettingsSection(glow)
                }
                1 -> AppearanceInlineControl(stringResource(R.string.chat_palette_title)) {
                    ChatPaletteControls()
                }
                2 -> AppearanceInlineControl(stringResource(R.string.agclio_chat_style)) {
                    val style by ChatDisplayPrefs.visualStyle.collectAsStateWithLifecycle()
                    val options = listOf(
                        ChatVisualStyle.MINIMAL to stringResource(R.string.agclio_chat_style_minimal),
                        ChatVisualStyle.STANDARD to stringResource(R.string.agclio_chat_style_standard),
                        ChatVisualStyle.ENGINEERING to stringResource(R.string.agclio_chat_style_engineering)
                    )
                    SettingsSegments(options, style, ChatDisplayPrefs::setVisualStyle)
                    DsButton(
                        text = stringResource(R.string.settings_dialog_live_preview),
                        onClick = { toggle("chatStylePreview") },
                        kind = DsButtonKind.SECONDARY,
                        minHeight = 36.dp,
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsExpandableContent(opened == "chatStylePreview") {
                        CompositionLocalProvider(LocalChatVisualStyle provides style) {
                            MarkdownContent(stringResource(R.string.agclio_chat_style_preview))
                        }
                    }
                }
                3 -> {
                    val enabled by ChatDisplayPrefs.chatPet.collectAsStateWithLifecycle()
                    DsSettingsRow(
                        stringResource(R.string.chat_companion_iris),
                        trailing = { DsSwitch(enabled, ChatDisplayPrefs::setChatPet) }
                    )
                }
            }
        }
    }
}

/** Chat content visibility is independent of theme styling. */
@Composable
internal fun ChatMessageDisplaySettings(cardBg: Color) {
    val displayPolicy by ChatDisplayPrefs.policy.collectAsStateWithLifecycle()
    DsSettingsGroup(5, containerColor = cardBg) { index ->
        when (index) {
            0 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_message_display)) {
                val displayModeOptions = listOf(
                    DsSegmentOption(ChatDisplayMode.CONCISE, stringResource(R.string.agclio_ui_display_concise)),
                    DsSegmentOption(ChatDisplayMode.STANDARD, stringResource(R.string.agclio_ui_display_standard)),
                    DsSegmentOption(ChatDisplayMode.DETAILED, stringResource(R.string.agclio_ui_display_detailed))
                )
                SettingsSegments(displayModeOptions.map { it.value to it.label }, displayPolicy.mode, { mode -> ChatDisplayPrefs.setMode(mode) })
            }
            1 -> DsSettingsRow(stringResource(R.string.agclio_display_thinking), trailing = { DsSwitch(displayPolicy.showThinking, ChatDisplayPrefs::setShowThinking) }, onClick = { ChatDisplayPrefs.setShowThinking(!displayPolicy.showThinking) })
            2 -> DsSettingsRow(stringResource(R.string.agclio_display_tool_calls), trailing = { DsSwitch(displayPolicy.showToolCalls, ChatDisplayPrefs::setShowToolCalls) }, onClick = { ChatDisplayPrefs.setShowToolCalls(!displayPolicy.showToolCalls) })
            3 -> DsSettingsRow(stringResource(R.string.agclio_display_tool_results), trailing = { DsSwitch(displayPolicy.showToolResults, ChatDisplayPrefs::setShowToolResults) }, onClick = { ChatDisplayPrefs.setShowToolResults(!displayPolicy.showToolResults) })
            else -> DsSettingsRow(stringResource(R.string.agclio_display_intermediate), trailing = { DsSwitch(displayPolicy.showIntermediateText, ChatDisplayPrefs::setShowIntermediateText) }, onClick = { ChatDisplayPrefs.setShowIntermediateText(!displayPolicy.showIntermediateText) })
        }
    }
}

/** Direct manipulation stays visible; only configuration detail opens on demand. */
@Composable
private fun AppearanceInlineControl(
    title: String,
    value: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    DsSpacedColumn(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalSpacing = AgclioDesign.spacing.sm
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
            if (value != null) {
                Text(
                    value,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        content()
    }
}

/**
 * Settings → Appearance card for selecting the chat composer's active-run border glow palette.
 * Shows a live preview pill and extensible preset chips (including multi-color blends & off).
 */
@Composable
private fun ComposerGlowSettingsSection(config: ComposerGlowConfig) {
    val isDark = isAppInDarkTheme()
    val prefs = ComposerGlowPrefs
    var previewPreset by remember { mutableStateOf<String?>(null) }
    val previewConfig = previewPreset?.let { config.copy(presetId = it) } ?: config
    val options = prefs.presets.associate { palette ->
        val label = when (palette.id) {
            prefs.PRESET_YELLOW -> stringResource(R.string.agclio_ui_glow_yellow)
            prefs.PRESET_BLUE_AURA -> stringResource(R.string.agclio_ui_glow_blue)
            prefs.PRESET_EMERALD -> stringResource(R.string.agclio_ui_glow_green)
            prefs.PRESET_VIOLET -> stringResource(R.string.agclio_ui_glow_purple)
            prefs.PRESET_PINK -> stringResource(R.string.agclio_ui_glow_pink)
            prefs.PRESET_TERRACOTTA -> stringResource(R.string.agclio_ui_glow_orange)
            prefs.PRESET_OCEAN -> stringResource(R.string.agclio_ui_glow_cyan)
            prefs.PRESET_AURORA -> stringResource(R.string.agclio_ui_glow_multi)
            else -> stringResource(R.string.agclio_ui_off)
        }
        palette.id to DsSegmentOption(palette.id, label)
    }
    val previewShape = RoundedCornerShape(AgclioDesign.radii.md)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .composerActiveBorderGlow(
                    active = previewConfig.isEnabled,
                    config = previewConfig,
                    cornerRadius = AgclioDesign.radii.md,
                    isDark = isDark
                )
                .clip(previewShape)
                .background(MaterialTheme.colorScheme.background)
                .then(
                    if (previewConfig.isEnabled) {
                        Modifier
                    } else {
                        Modifier.border(
                            AgclioDesign.borders.hairline,
                            MaterialTheme.colorScheme.outlineVariant,
                            previewShape
                        )
                    }
                )
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(AgclioDesign.spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (previewConfig.isEnabled) stringResource(R.string.agclio_ui_glow_preview)
                    else stringResource(R.string.agclio_ui_glow_preview_off),
                    style = AgclioDesign.typography.rowSubtitle,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    options[previewConfig.presetId]?.label ?: stringResource(R.string.agclio_ui_custom),
                    style = AgclioDesign.typography.rowSubtitle
                )
            }
        }
        val rows = listOf(
            listOf(prefs.PRESET_YELLOW, prefs.PRESET_BLUE_AURA, prefs.PRESET_EMERALD, prefs.PRESET_VIOLET, prefs.PRESET_PINK),
            listOf(prefs.PRESET_TERRACOTTA, prefs.PRESET_OCEAN, prefs.PRESET_AURORA, prefs.PRESET_OFF)
        )
        rows.forEach { ids ->
            DsSlidingSelector(
                options = ids.mapNotNull(options::get),
                selected = config.presetId,
                onSelect = prefs::selectPreset,
                style = DsSlidingSelectorStyle.HighContrast,
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
                itemContentPadding = PaddingValues(horizontal = 2.dp, vertical = DsSlidingSelectorSize.Standard.verticalPadding),
                onPreviewChange = { previewPreset = it }
            )
        }
    }
}
