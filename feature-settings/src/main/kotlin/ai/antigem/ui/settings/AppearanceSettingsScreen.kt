@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import androidx.lifecycle.compose.collectAsStateWithLifecycle


import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.LocalChatVisualStyle
import androidx.compose.runtime.CompositionLocalProvider
import ai.antigem.data.preferences.ChatDisplayPrefs
import androidx.annotation.StringRes
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.composerActiveBorderGlow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelQuota
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import ai.antigem.theme.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.data.updater.AppUpdateInfo
import ai.antigem.ui.updater.AppUpdateDialog
import ai.antigem.data.local.LocalServerManager
import android.app.DownloadManager
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import android.util.Log
import ai.antigem.data.admin.AntiGemDeviceAdminReceiver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONObject
import org.json.JSONArray
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.IdeApiClient


/**
 * Settings → Themes: self-contained slice backed directly by [AuthPreferences].
 */
@Composable
internal fun ThemesSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val themeMode by authPrefs.themeMode.collectAsStateWithLifecycle(initialValue = authPrefs.getThemeModeSync())

    ThemesSubScreen(
        themeMode = themeMode,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSetThemeMode = { mode ->
            settingsWriteScope.launch { authPrefs.saveThemeMode(mode) }
        }
    )
}

/**
 * Settings → Appearance: self-contained slice backed directly by [AuthPreferences].
 * Chat display preferences are shared with the active chat screen.
 */
@Composable
internal fun AppearanceSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenThemes: () -> Unit = {}
) {
    val chatFontScale by authPrefs.chatFontScale.collectAsStateWithLifecycle(initialValue = 1.0f)
    val themeMode by authPrefs.themeMode.collectAsStateWithLifecycle(initialValue = authPrefs.getThemeModeSync())

    AppearanceSubScreen(
        themeMode = themeMode,
        onSetThemeMode = { mode ->
            settingsWriteScope.launch { authPrefs.saveThemeMode(mode) }
        },
        chatFontScale = chatFontScale,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onOpenThemes = onOpenThemes,
        onSetChatFontScale = { scale ->
            settingsWriteScope.launch { authPrefs.saveChatFontScale(scale) }
        }
    )
}

// ==========================================
// SUB-SCREEN: THEMES (light / dark mode, theme gallery)
// ==========================================
@Composable
private fun ThemesSubScreen(
    themeMode: String,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSetThemeMode: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
    ) {
        val themes = listOf(
            Triple("SYSTEM", stringResource(R.string.review_ui_theme_system), DsRoundedIcons.SystemTheme),
            Triple("LIGHT", stringResource(R.string.review_ui_theme_light), DsRoundedIcons.Sun),
            Triple("DARK", stringResource(R.string.review_ui_theme_dark), DsRoundedIcons.Theme)
        )
        val themeOptions = remember(themes) {
            themes.map { (mode, label, _) ->
                ai.antigem.ui.designsystem.DsSegmentOption(value = mode, label = label)
            }
        }
        val normalizedThemeMode = remember(themeMode) {
            when {
                themeMode.equals("LIGHT", ignoreCase = true) -> "LIGHT"
                themeMode.equals("DARK", ignoreCase = true) -> "DARK"
                else -> "SYSTEM"
            }
        }

        ai.antigem.ui.designsystem.DsGroupedCard {
            Box(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md)) {
                SettingsSegments(themeOptions.map { it.value to it.label }, normalizedThemeMode, onSetThemeMode)
            }
        }
    }
}

// ==========================================
// SUB-SCREEN 1: APPEARANCE
// ==========================================
@Composable
private fun AppearanceSubScreen(
    themeMode: String,
    onSetThemeMode: (String) -> Unit,
    chatFontScale: Float,
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenThemes: () -> Unit,
    onSetChatFontScale: (Float) -> Unit
) {
    val navCtx = LocalContext.current
    LaunchedEffect(navCtx) {
        ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(navCtx)
        ai.antigem.theme.BackTransitionStylePrefs.ensureInit(navCtx)
    }
    val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsStateWithLifecycle()
    val backTransitionStyle by ai.antigem.theme.BackTransitionStylePrefs.style.collectAsStateWithLifecycle()
    val contextPosition by ai.antigem.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val workspaceLayout by ai.antigem.data.preferences.ChatNavStylePrefs.workspaceLayout.collectAsStateWithLifecycle()
    val capsuleLongPress by ai.antigem.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    LaunchedEffect(navCtx) { ai.antigem.data.preferences.ComposerGlowPrefs.init(navCtx) }
    val glow by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsStateWithLifecycle()
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggle(id: String) { opened = if (opened == id) null else id }
    Column(
        modifier = Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
    ) {
        val themeOptions = listOf(
            "SYSTEM" to stringResource(R.string.review_ui_theme_system),
            "LIGHT" to stringResource(R.string.review_ui_theme_light),
            "DARK" to stringResource(R.string.review_ui_theme_dark)
        )
        val normalizedThemeMode = when {
            themeMode.equals("LIGHT", ignoreCase = true) -> "LIGHT"
            themeMode.equals("DARK", ignoreCase = true) -> "DARK"
            else -> "SYSTEM"
        }
        DsSectionHeader(stringResource(SettingsSection.THEMES.titleRes))
        ai.antigem.ui.designsystem.DsGroupedCard {
            Box(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md)) {
                SettingsSegments(themeOptions, normalizedThemeMode, onSetThemeMode)
            }
        }
        DsSectionHeader(stringResource(R.string.agclio_ui_general))
        DsSettingsGroup(4, containerColor = cardBg) { index ->
            when (index) {
                3 -> AppearanceInlineControl("返回动画风格（临时）") {
                    SettingsSegments(
                        ai.antigem.theme.BackTransitionStyle.entries.map { it to it.label },
                        backTransitionStyle,
                        { ai.antigem.theme.BackTransitionStylePrefs.setStyle(navCtx, it) }
                    )
                }
                2 -> AppearanceInlineControl(stringResource(R.string.agclio_material_title)) {
                    val manager = ai.antigem.theme.ThemeManager
                    val blur = if (manager.frostedGlassEnabled) manager.glassBlurRadius else 0
                    val materialStyleOptions = remember {
                        listOf(
                            DsSegmentOption(ai.antigem.theme.GlassMaterialStyle.FROSTED, "标准磨砂"),
                            DsSegmentOption(ai.antigem.theme.GlassMaterialStyle.LIQUID_GLASS, "液态玻璃")
                        )
                    }
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        options = materialStyleOptions,
                        selected = manager.glassMaterialStyle,
                        onSelect = { manager.updateGlassMaterialStyle(it) },
                        modifier = Modifier.fillMaxWidth(),
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        equalWidth = true,
                        size = DsSlidingSelectorSize.Standard
                    )
                    Text(
                        text = if (manager.glassMaterialStyle == ai.antigem.theme.GlassMaterialStyle.LIQUID_GLASS) {
                            "启用边缘折射与顶部渐进模糊，对 GPU 性能要求较高。"
                        } else {
                            "轻量均匀磨砂模糊，兼容性与帧率更稳。"
                        },
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agclio_material_blur),
                            style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.agclio_material_strength, blur),
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DsSlider(
                        value = blur.toFloat(),
                        onValueChange = { manager.updateMaterialBlur(kotlin.math.round(it).toInt()) },
                        valueRange = 0f..64f,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agclio_material_transparency),
                            style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                        Text("${manager.cardTransparency}%", style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DsSlider(
                        value = manager.cardTransparency.toFloat(),
                        onValueChange = { manager.updateCardTransparency(kotlin.math.round(it).toInt()) },
                        valueRange = 0f..60f,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "胶囊选择器样式",
                        style = AntiGemDesign.typography.rowTitle
                    )
                    val capsuleStyleOptions = remember {
                        listOf(
                            DsSegmentOption(ai.antigem.theme.CapsuleSelectorStyle.MONOCHROME, "黑白高对比"),
                            DsSegmentOption(ai.antigem.theme.CapsuleSelectorStyle.SOFT_MIST, "轻雾填充")
                        )
                    }
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        options = capsuleStyleOptions,
                        selected = manager.capsuleSelectorStyle,
                        onSelect = { manager.updateCapsuleSelectorStyle(it) },
                        modifier = Modifier.fillMaxWidth(),
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        equalWidth = true,
                        size = DsSlidingSelectorSize.Standard
                    )
                    Text(
                        text = if (manager.capsuleSelectorStyle == ai.antigem.theme.CapsuleSelectorStyle.MONOCHROME) {
                            "高对比实心滑块，浅色下墨黑高亮、深色下反白。"
                        } else {
                            "极细描边外槽配柔和中性灰填充，无阴影更轻盈。"
                        },
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                0 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_top_navigation)) {
                    val navStyleOptions = listOf(
                            ai.antigem.ui.designsystem.DsSegmentOption(
                                ai.antigem.data.preferences.ChatNavStyle.FLOATING_DROPDOWN,
                                stringResource(R.string.agclio_ui_nav_single)
                            ),
                            ai.antigem.ui.designsystem.DsSegmentOption(
                                ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE,
                                "折叠胶囊"
                            ),
                            ai.antigem.ui.designsystem.DsSegmentOption(
                                ai.antigem.data.preferences.ChatNavStyle.GESTURE_SWIPE_CAPSULE,
                                "滑动胶囊"
                            )
                        )
                    SettingsSegments(navStyleOptions.map { it.value to it.label }, navStyle, { style -> ai.antigem.data.preferences.ChatNavStylePrefs.setStyle(navCtx, style) })
                    val capsuleAvailable = navStyle.usesBottomWorkspace
                    val positions = buildList {
                        if (capsuleAvailable) add(ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE to stringResource(R.string.agclio_context_position_capsule))
                        add(ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_TOP to stringResource(R.string.agclio_context_position_upper))
                        add(ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_BOTTOM to stringResource(R.string.agclio_context_position_bottom))
                    }
                    val effectivePosition = if (!capsuleAvailable && contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE)
                        ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_BOTTOM else contextPosition
                    Text(stringResource(R.string.agclio_context_position), style = AntiGemDesign.typography.rowTitle)
                    SettingsSegments(positions, effectivePosition, { ai.antigem.data.preferences.ChatNavStylePrefs.setContextPosition(navCtx, it) })
                    if (capsuleAvailable) {
                        Text(stringResource(R.string.agclio_workspace_layout), style = AntiGemDesign.typography.rowTitle)
                        SettingsSegments(
                            listOf(
                                ai.antigem.data.preferences.ComposerWorkspaceLayout.COMPACT to stringResource(R.string.agclio_workspace_layout_compact),
                                ai.antigem.data.preferences.ComposerWorkspaceLayout.SEPARATE to stringResource(R.string.agclio_workspace_layout_separate)
                            ),
                            workspaceLayout,
                            { ai.antigem.data.preferences.ChatNavStylePrefs.setWorkspaceLayout(navCtx, it) }
                        )
                        Text(stringResource(R.string.agclio_capsule_long_press), style = AntiGemDesign.typography.rowTitle)
                        SettingsSegments(
                            listOf(
                                ai.antigem.data.preferences.CapsuleLongPressAction.CONTEXT to stringResource(R.string.agclio_capsule_action_context),
                                ai.antigem.data.preferences.CapsuleLongPressAction.MODEL to stringResource(R.string.agclio_capsule_action_model)
                            ),
                            capsuleLongPress,
                            { ai.antigem.data.preferences.ChatNavStylePrefs.setLongPressAction(navCtx, it) }
                        )
                        if (capsuleLongPress == ai.antigem.data.preferences.CapsuleLongPressAction.MODEL && effectivePosition == ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE) {
                            Text(stringResource(R.string.agclio_capsule_double_tap_hint), style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                1 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_chat_font), "${(chatFontScale * 100).toInt()}%") {
                    DsSlider(
                        value = chatFontScale.coerceIn(0.75f, 1.60f),
                        onValueChange = { value ->
                            val scale = (kotlin.math.round(value * 20f) / 20f).coerceIn(0.75f, 1.60f)
                            if (scale != chatFontScale) onSetChatFontScale(scale)
                        },
                        valueRange = 0.75f..1.60f,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DsButton(
                            text = stringResource(R.string.settings_dialog_live_preview),
                            onClick = { toggle("fontPreview") },
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            modifier = Modifier.weight(1f)
                        )
                        if (chatFontScale != 1.0f) DsButton(
                            text = stringResource(R.string.agclio_ui_reset),
                            onClick = { onSetChatFontScale(1.0f) },
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    DsExpandableContent(opened == "fontPreview") {
                        Column(Modifier.fillMaxWidth().padding(vertical = AntiGemDesign.spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                Surface(shape = RoundedCornerShape(AntiGemDesign.radii.lg), color = dsSoftSelectedFill()) {
                                    Text(stringResource(R.string.settings_dialog_how_does_antigem_connect_to_agy_hub),
                                        modifier = Modifier.padding(AntiGemDesign.spacing.md), fontSize = (13 * chatFontScale).sp)
                                }
                            }
                            Text(stringResource(R.string.settings_dialog_antigem_connects_via_grpc_web_to_stream),
                                fontSize = (13 * chatFontScale).sp, lineHeight = (19 * chatFontScale).sp)
                        }
                    }
                }
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_ui_chat))
        DsSettingsGroup(3, containerColor = cardBg) { index ->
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
                    CompositionLocalProvider(LocalChatVisualStyle provides style) {
                        MarkdownContent(stringResource(R.string.agclio_chat_style_preview))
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
            0 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_message_display)) {
                val displayModeOptions = listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.CONCISE, stringResource(R.string.agclio_ui_display_concise)),
                    ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.STANDARD, stringResource(R.string.agclio_ui_display_standard)),
                    ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.DETAILED, stringResource(R.string.agclio_ui_display_detailed))
                )
                SettingsSegments(displayModeOptions.map { it.value to it.label }, displayPolicy.mode, { mode -> ChatDisplayPrefs.setMode(mode) })
            }
            1 -> DsSettingsRow(stringResource(R.string.agclio_display_thinking), trailing = { DsSwitch(displayPolicy.showThinking, ChatDisplayPrefs::setShowThinking) })
            2 -> DsSettingsRow(stringResource(R.string.agclio_display_tool_calls), trailing = { DsSwitch(displayPolicy.showToolCalls, ChatDisplayPrefs::setShowToolCalls) })
            3 -> DsSettingsRow(stringResource(R.string.agclio_display_tool_results), trailing = { DsSwitch(displayPolicy.showToolResults, ChatDisplayPrefs::setShowToolResults) })
            else -> DsSettingsRow(stringResource(R.string.agclio_display_intermediate), trailing = { DsSwitch(displayPolicy.showIntermediateText, ChatDisplayPrefs::setShowIntermediateText) })
        }
    }
}

/** Terminal launcher preferences belong to terminal settings. */
@Composable
internal fun TerminalLauncherSettings(authPrefs: AuthPreferences, cardBg: Color) {
    val context = LocalContext.current
    var isTerminalLauncherEnabled by remember(context) {
        mutableStateOf(ai.antigem.data.device.TerminalLauncherManager.isLauncherEnabled(context))
    }
    var terminalLauncherStyle by remember(context) {
        mutableStateOf(ai.antigem.data.device.TerminalLauncherManager.getLauncherStyle(context))
    }
    val coroutineScope = rememberCoroutineScope()
    fun setTerminalStyle(style: String) {
        terminalLauncherStyle = style
        ai.antigem.data.device.TerminalLauncherManager.applyLauncherSetting(context = context, enabled = true, style = style)
        coroutineScope.launch { authPrefs.setTerminalLauncherStyle(style) }
    }
    DsSectionHeader(stringResource(R.string.agclio_ui_terminal))
    DsSettingsGroup(if (isTerminalLauncherEnabled) 2 else 1, containerColor = cardBg) { index ->
        when (index) {
            0 -> DsSettingsRow(stringResource(R.string.settings_dialog_separate_terminal_app_icon),
                trailing = { DsSwitch(isTerminalLauncherEnabled, { enable ->
                    isTerminalLauncherEnabled = enable
                    ai.antigem.data.device.TerminalLauncherManager.applyLauncherSetting(
                        context = context, enabled = enable, style = terminalLauncherStyle)
                    coroutineScope.launch { authPrefs.setTerminalLauncherEnabled(enable) }
                }) })
            1 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_icon_style)) {
                SettingsSegments(
                    listOf(
                        ai.antigem.data.device.TerminalLauncherManager.STYLE_ANTITERM to "AntiTerm",
                        ai.antigem.data.device.TerminalLauncherManager.STYLE_TERMUX to "Termux"
                    ),
                    terminalLauncherStyle,
                    ::setTerminalStyle
                )
            }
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
    Column(
        Modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
            if (value != null) Text(value, style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        content()
    }
}

/**
 * Settings → Appearance card for selecting the chat composer's active-run border glow palette.
 * Shows a live preview pill and extensible preset chips (including multi-color blends & off).
 */
@Composable
private fun ComposerGlowSettingsSection(config: ai.antigem.data.preferences.ComposerGlowConfig) {
    val isDark = isAppInDarkTheme()
    val prefs = ai.antigem.data.preferences.ComposerGlowPrefs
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
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        Surface(
            modifier = Modifier.fillMaxWidth().composerActiveBorderGlow(
                active = previewConfig.isEnabled, config = previewConfig,
                cornerRadius = AntiGemDesign.radii.md, isDark = isDark
            ),
            shape = RoundedCornerShape(AntiGemDesign.radii.md),
            color = MaterialTheme.colorScheme.background,
            border = if (previewConfig.isEnabled) null else BorderStroke(
                AntiGemDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant
            )
        ) {
            Row(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md),
                verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (previewConfig.isEnabled) stringResource(R.string.agclio_ui_glow_preview)
                    else stringResource(R.string.agclio_ui_glow_preview_off),
                    style = AntiGemDesign.typography.rowSubtitle, modifier = Modifier.weight(1f)
                )
                Text(options[previewConfig.presetId]?.label ?: stringResource(R.string.agclio_ui_custom),
                    style = AntiGemDesign.typography.rowSubtitle)
            }
        }
        val rows = listOf(
            listOf(prefs.PRESET_YELLOW, prefs.PRESET_BLUE_AURA, prefs.PRESET_EMERALD, prefs.PRESET_VIOLET, prefs.PRESET_PINK),
            listOf(prefs.PRESET_TERRACOTTA, prefs.PRESET_OCEAN, prefs.PRESET_AURORA, prefs.PRESET_OFF)
        )
        rows.forEach { ids ->
            ai.antigem.ui.designsystem.DsSlidingSelector(
                options = ids.mapNotNull(options::get),
                selected = config.presetId,
                onSelect = prefs::selectPreset,
                style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
                itemContentPadding = PaddingValues(horizontal = 2.dp, vertical = DsSlidingSelectorSize.Standard.verticalPadding),
                onPreviewChange = { previewPreset = it }
            )
        }
    }
}
