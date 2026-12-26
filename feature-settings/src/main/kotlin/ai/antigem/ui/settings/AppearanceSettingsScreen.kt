@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.ChatDisplayPrefs
import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.CapsuleSelectorStyle
import ai.antigem.theme.DarkSurfaceStyle
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.derivePrismColorScheme
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.LocalChatVisualStyle
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DS_DEEP_CHROMA_BASE_COLOR
import ai.antigem.ui.designsystem.DsMiniScreenThumb
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPreviewChoice
import ai.antigem.ui.designsystem.DsPreviewChoiceGroup
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlider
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
    }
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
    val isCurrentlyDark = isAppInDarkTheme()
    val isGlass = manager.glassMaterialStyle != GlassMaterialStyle.SOLID

    DsSettingsSubPage {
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
                            splitDarkCard = activeDarkPreviewScheme.surfaceContainer,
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
                            cardColor = activeDarkPreviewScheme.surfaceContainer,
                            accentColor = activeDarkPreviewScheme.primary,
                            glassStyle = isGlass,
                            deepChroma = manager.deepChromaEnabled
                        )
                    }
                )
            ),
            selected = normalizedThemeMode,
            onSelect = onSetThemeMode,
            cardBg = cardBg
        )

        // 3. Dark Surface preview selector (Standard vs Pure Black OLED vs Deep Chroma)
        val oledSubtitle = if (isCurrentlyDark) {
            stringResource(R.string.prism_dark_surface_oled_desc)
        } else {
            stringResource(R.string.prism_dark_surface_light_mode_hint)
        }
        val deepChromaSubtitle = if (isCurrentlyDark) {
            stringResource(R.string.prism_dark_surface_deep_chroma_desc)
        } else {
            stringResource(R.string.prism_dark_surface_light_mode_hint)
        }
        DsPreviewChoiceGroup(
            title = stringResource(R.string.prism_section_dark_surface),
            choices = listOf(
                DsPreviewChoice(
                    value = DarkSurfaceStyle.STANDARD,
                    label = stringResource(R.string.prism_dark_surface_standard),
                    subtitle = stringResource(R.string.prism_dark_surface_standard_desc),
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = standardDarkScheme.background,
                            cardColor = standardDarkScheme.surfaceContainer,
                            accentColor = standardDarkScheme.primary,
                            glassStyle = isGlass
                        )
                    }
                ),
                DsPreviewChoice(
                    value = DarkSurfaceStyle.PURE_BLACK,
                    label = stringResource(R.string.prism_dark_surface_oled),
                    subtitle = oledSubtitle,
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = oledDarkScheme.background,
                            cardColor = oledDarkScheme.surfaceContainer,
                            accentColor = oledDarkScheme.primary,
                            glassStyle = isGlass
                        )
                    }
                ),
                DsPreviewChoice(
                    value = DarkSurfaceStyle.DEEP_CHROMA,
                    label = stringResource(R.string.prism_dark_surface_deep_chroma),
                    subtitle = deepChromaSubtitle,
                    preview = {
                        DsMiniScreenThumb(
                            surfaceColor = DS_DEEP_CHROMA_BASE_COLOR,
                            cardColor = standardDarkScheme.surfaceContainer.copy(alpha = 0.78f),
                            accentColor = standardDarkScheme.primary,
                            glassStyle = true,
                            deepChroma = true
                        )
                    }
                )
            ),
            selected = manager.darkSurfaceStyle,
            onSelect = { manager.updateDarkSurfaceStyle(it) },
            cardBg = cardBg
        )

        // 4. Accent Color & Color Style
        AppearanceAccentSection(
            defaultColor = if (isCurrentlyDark) baseDarkScheme.primary else baseLightScheme.primary,
            cardBg = cardBg
        )

        AppearanceMaterialSection(cardBg)

        // Popup & Card Motion
        DsSectionHeader(stringResource(R.string.agclio_popup_motion_title))
        DsSettingsGroup(1, containerColor = cardBg) {
            Column(modifier = Modifier.fillMaxWidth()) {
                var motionPreviewOpen by remember { mutableStateOf(false) }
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = AgclioDesign.spacing.lg,
                            end = AgclioDesign.spacing.lg,
                            bottom = AgclioDesign.spacing.md
                        ),
                    horizontalArrangement = Arrangement.End
                ) {
                    Box {
                        val trigger = rememberDsPopupTriggerState()
                        DsButton(
                            text = stringResource(R.string.agclio_popup_motion_preview_button),
                            onClick = { motionPreviewOpen = !motionPreviewOpen },
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 32.dp,
                            modifier = Modifier.dsCollapseRebound(expanded = motionPreviewOpen, trigger = trigger)
                        )
                        DsAnchoredPopup(
                            expanded = motionPreviewOpen,
                            trigger = trigger,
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

        // 7. General & Chat Display
        DsSectionHeader(stringResource(R.string.agclio_ui_general))
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> {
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
                    ).map { (v, l) -> DsSegmentOption(v, l) }
                    val changeError = stringResource(R.string.agclio_language_change_failed)
                    DsOptionRow(
                        title = stringResource(R.string.agclio_language_title),
                        options = languageOptions,
                        selected = selectedLanguage,
                        onSelect = { tag ->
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
                    )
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
                                    stringResource(R.string.settings_dialog_preview_assistant_sample),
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
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> AppearanceInlineControl(stringResource(R.string.chat_palette_title)) {
                    ChatPaletteControls()
                }
                else -> {
                    val style by ChatDisplayPrefs.visualStyle.collectAsStateWithLifecycle()
                    val options = listOf(
                        ChatVisualStyle.MINIMAL to stringResource(R.string.agclio_chat_style_minimal),
                        ChatVisualStyle.STANDARD to stringResource(R.string.agclio_chat_style_standard),
                        ChatVisualStyle.ENGINEERING to stringResource(R.string.agclio_chat_style_engineering)
                    ).map { (v, l) -> DsSegmentOption(v, l) }
                    Column(modifier = Modifier.fillMaxWidth()) {
                        DsOptionRow(
                            title = stringResource(R.string.agclio_chat_style),
                            options = options,
                            selected = style,
                            onSelect = ChatDisplayPrefs::setVisualStyle
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = AgclioDesign.spacing.lg,
                                    end = AgclioDesign.spacing.lg,
                                    bottom = AgclioDesign.spacing.md
                                ),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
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
                    }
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
            0 -> {
                val displayModeOptions = listOf(
                    DsSegmentOption(ChatDisplayMode.CONCISE, stringResource(R.string.agclio_ui_display_concise)),
                    DsSegmentOption(ChatDisplayMode.STANDARD, stringResource(R.string.agclio_ui_display_standard)),
                    DsSegmentOption(ChatDisplayMode.DETAILED, stringResource(R.string.agclio_ui_display_detailed))
                )
                DsOptionRow(
                    title = stringResource(R.string.agclio_ui_message_display),
                    options = displayModeOptions,
                    selected = displayPolicy.mode,
                    onSelect = { mode -> ChatDisplayPrefs.setMode(mode) }
                )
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
internal fun AppearanceInlineControl(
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

