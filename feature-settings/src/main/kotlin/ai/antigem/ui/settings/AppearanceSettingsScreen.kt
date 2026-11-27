@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.preferences.ChatInlineAccent
import ai.antigem.data.preferences.ChatDisplayPrefs
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.annotation.StringRes
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.composerActiveBorderGlow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.ui.text.style.TextOverflow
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
    val themeMode by authPrefs.themeMode.collectAsState(initial = authPrefs.getThemeModeSync())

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
 * Consumers (ChatScreen, MainActivity floating switcher) subscribe independently to the
 * same DataStore single source of truth so updates sync immediately across screens.
 */
@Composable
internal fun AppearanceSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val chatFontScale by authPrefs.chatFontScale.collectAsState(initial = 1.0f)
    val floatingSwitcherOrientation by authPrefs.floatingSwitcherOrientation.collectAsState(initial = "VERTICAL")
    val floatingSwitcherItems by authPrefs.floatingSwitcherItems.collectAsState(
        initial = listOf("chat", "ide", "terminal", "notes", "files")
    )
    val floatingSwitcherAutoCollapseSec by authPrefs.floatingSwitcherAutoCollapseSec.collectAsState(initial = 0)
    val chatHeaderItems by authPrefs.chatHeaderItems.collectAsState(initial = listOf("newchat"))

    AppearanceSubScreen(
        authPrefs = authPrefs,
        chatFontScale = chatFontScale,
        floatingSwitcherOrientation = floatingSwitcherOrientation,
        floatingSwitcherItems = floatingSwitcherItems,
        floatingSwitcherAutoCollapseSec = floatingSwitcherAutoCollapseSec,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSetChatFontScale = { scale ->
            settingsWriteScope.launch { authPrefs.saveChatFontScale(scale) }
        },
        onSetFloatingSwitcherOrientation = { orientation ->
            settingsWriteScope.launch { authPrefs.saveFloatingSwitcherOrientation(orientation) }
        },
        onSetFloatingSwitcherItems = { items ->
            settingsWriteScope.launch { authPrefs.saveFloatingSwitcherItems(items) }
        },
        onSetFloatingSwitcherAutoCollapseSec = { sec ->
            settingsWriteScope.launch { authPrefs.saveFloatingSwitcherAutoCollapseSec(sec) }
        },
        onResetFloatingSwitcherPosition = {
            settingsWriteScope.launch { authPrefs.saveFloatingSwitcherPosition(0.95f, 0.50f) }
        },
        chatHeaderItems = chatHeaderItems,
        onSetChatHeaderItems = { items ->
            settingsWriteScope.launch { authPrefs.saveChatHeaderItems(items) }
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
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val themes = listOf(
            Triple("SYSTEM", stringResource(R.string.review_ui_theme_system), Icons.Outlined.BrightnessAuto),
            Triple("LIGHT", stringResource(R.string.review_ui_theme_light), Icons.Outlined.LightMode),
            Triple("DARK", stringResource(R.string.review_ui_theme_dark), Icons.Outlined.DarkMode)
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
    authPrefs: AuthPreferences,
    chatFontScale: Float,
    floatingSwitcherOrientation: String,
    floatingSwitcherItems: List<String>,
    floatingSwitcherAutoCollapseSec: Int,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSetChatFontScale: (Float) -> Unit,
    onSetFloatingSwitcherOrientation: (String) -> Unit,
    onSetFloatingSwitcherItems: (List<String>) -> Unit,
    onSetFloatingSwitcherAutoCollapseSec: (Int) -> Unit,
    onResetFloatingSwitcherPosition: () -> Unit,
    chatHeaderItems: List<String>,
    onSetChatHeaderItems: (List<String>) -> Unit
) {
    val navCtx = LocalContext.current
    LaunchedEffect(navCtx) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(navCtx) }
    val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsState()
    val contextPosition by ai.antigem.data.preferences.ChatNavStylePrefs.contextPosition.collectAsState()
    val capsuleLongPress by ai.antigem.data.preferences.ChatNavStylePrefs.longPressAction.collectAsState()
    val displayPolicy by ai.antigem.data.preferences.ChatDisplayPrefs.policy.collectAsState()
    LaunchedEffect(navCtx) { ai.antigem.data.preferences.ComposerGlowPrefs.init(navCtx) }
    val glow by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsState()
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggle(id: String) { opened = if (opened == id) null else id }
    val context = LocalContext.current
    var isTerminalLauncherEnabled by remember(context) {
        mutableStateOf(ai.antigem.data.preferences.TerminalLauncherManager.isLauncherEnabled(context))
    }
    var terminalLauncherStyle by remember(context) {
        mutableStateOf(ai.antigem.data.preferences.TerminalLauncherManager.getLauncherStyle(context))
    }
    val coroutineScope = rememberCoroutineScope()
    fun setTerminalStyle(style: String) {
        terminalLauncherStyle = style
        ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(context = context, enabled = true, style = style)
        coroutineScope.launch { authPrefs.setTerminalLauncherStyle(style) }
    }

    Column(
        modifier = Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState())
            .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
    ) {
        DsSectionHeader(stringResource(R.string.agclio_ui_general))
        DsSettingsGroup(4, containerColor = cardBg) { index ->
            when (index) {
                3 -> AppearanceInlineControl(stringResource(R.string.agclio_material_title)) {
                    val manager = ai.antigem.theme.ThemeManager
                    SettingsSegments(
                        listOf(
                            false to stringResource(R.string.agclio_material_standard),
                            true to stringResource(R.string.agclio_material_frosted)
                        ),
                        manager.frostedGlassEnabled,
                        manager::selectFrostedGlass
                    )
                    if (manager.frostedGlassEnabled) {
                        Text(
                            stringResource(R.string.agclio_material_strength, manager.glassBlurRadius),
                            style = AntiGemDesign.typography.rowSubtitle
                        )
                        DsSlider(
                            value = manager.glassBlurRadius.toFloat(),
                            onValueChange = { manager.updateGlassRadius(kotlin.math.round(it).toInt()) },
                            valueRange = 12f..32f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                0 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_top_navigation)) {
                    val navStyleOptions = listOf(
                            ai.antigem.ui.designsystem.DsSegmentOption(
                                ai.antigem.data.preferences.ChatNavStyle.FLOATING_DROPDOWN,
                                stringResource(R.string.agclio_ui_nav_single)
                            ),
                            ai.antigem.ui.designsystem.DsSegmentOption(
                                ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE,
                                stringResource(R.string.agclio_ui_nav_capsule_workspace)
                            )
                        )
                    SettingsSegments(navStyleOptions.map { it.value to it.label }, navStyle, { style -> ai.antigem.data.preferences.ChatNavStylePrefs.setStyle(navCtx, style) })
                    val capsuleAvailable = navStyle == ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE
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
                1 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_message_display)) {
                    val displayModeOptions = listOf(
                            ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.CONCISE, stringResource(R.string.agclio_ui_display_concise)),
                            ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.STANDARD, stringResource(R.string.agclio_ui_display_standard)),
                            ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.DETAILED, stringResource(R.string.agclio_ui_display_detailed))
                        )
                    SettingsSegments(displayModeOptions.map { it.value to it.label }, displayPolicy.mode, { mode -> ai.antigem.data.preferences.ChatDisplayPrefs.setMode(mode) })
                }
                2 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_chat_font), "${(chatFontScale * 100).toInt()}%") {
                    DsSlider(
                        value = chatFontScale.coerceIn(0.75f, 1.60f),
                        onValueChange = { value ->
                            val scale = (kotlin.math.round(value * 20f) / 20f).coerceIn(0.75f, 1.60f)
                            if (scale != chatFontScale) onSetChatFontScale(scale)
                        },
                        valueRange = 0.75f..1.60f,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        DsButton(
                            text = stringResource(R.string.settings_dialog_live_preview),
                            onClick = { toggle("fontPreview") },
                            kind = DsButtonKind.TEXT,
                            modifier = Modifier.weight(1f)
                        )
                        if (chatFontScale != 1.0f) DsButton(stringResource(R.string.agclio_ui_reset),
                            { onSetChatFontScale(1.0f) }, kind = DsButtonKind.TEXT)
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
                1 -> AppearanceInlineControl(stringResource(R.string.agclio_inline_accent)) {
                    ChatInlineAccentSettings()
                }
                2 -> AppearanceDetailRow(stringResource(R.string.agclio_ui_chat_shortcuts), stringResource(R.string.agclio_ui_item_count, chatHeaderItems.size), opened == "chatIcons", { toggle("chatIcons") }) {
                    AppearanceShortcutList(chatHeaderItems, onSetChatHeaderItems, floating = false)
                }
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_ui_floating_navigation))
        DsSettingsGroup(4, containerColor = cardBg) { index ->
            when (index) {
                0 -> AppearanceInlineControl(stringResource(R.string.settings_dialog_layout_orientation)) {
                    val orientationOptions = listOf(
                        ai.antigem.ui.designsystem.DsSegmentOption("VERTICAL", stringResource(R.string.settings_dialog_vertical)),
                        ai.antigem.ui.designsystem.DsSegmentOption("HORIZONTAL", stringResource(R.string.settings_dialog_horizontal))
                    )
                    val normalizedOrientation = if (floatingSwitcherOrientation.equals("VERTICAL", ignoreCase = true)) {
                        "VERTICAL"
                    } else {
                        "HORIZONTAL"
                    }
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        options = orientationOptions,
                        selected = normalizedOrientation,
                        onSelect = onSetFloatingSwitcherOrientation,
                        equalWidth = true,
                        contentPadding = PaddingValues(4.dp),
                        itemSpacing = 4.dp,
                        itemContentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        minItemHeight = 38.dp
                    ) { option, _, contentColor ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (option.value == "VERTICAL") DsRoundedIcons.Up else DsRoundedIcons.Right,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = option.label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = contentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                }
                1 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_auto_collapse)) {
                    val timeouts = listOf(
                        ai.antigem.ui.designsystem.DsSegmentOption(0, stringResource(R.string.review_ui_never)),
                        ai.antigem.ui.designsystem.DsSegmentOption(3, "3s"),
                        ai.antigem.ui.designsystem.DsSegmentOption(5, "5s"),
                        ai.antigem.ui.designsystem.DsSegmentOption(10, "10s"),
                        ai.antigem.ui.designsystem.DsSegmentOption(15, "15s")
                    )
                    SettingsSegments(timeouts.map { it.value to it.label }, floatingSwitcherAutoCollapseSec, onSetFloatingSwitcherAutoCollapseSec)

                }
                2 -> AppearanceDetailRow(stringResource(R.string.agclio_ui_icon_order), stringResource(R.string.agclio_ui_item_count, floatingSwitcherItems.size), opened == "floatingIcons", { toggle("floatingIcons") }) {
                    AppearanceShortcutList(floatingSwitcherItems, onSetFloatingSwitcherItems, floating = true)
                }
                3 -> DsSettingsRow(stringResource(R.string.agclio_ui_reset_floating_position), icon = DsRoundedIcons.Refresh, onClick = onResetFloatingSwitcherPosition)
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_ui_terminal))
        DsSettingsGroup(if (isTerminalLauncherEnabled) 2 else 1, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(R.string.settings_dialog_separate_terminal_app_icon),
                    trailing = { DsSwitch(isTerminalLauncherEnabled, { enable ->
                        isTerminalLauncherEnabled = enable
                        ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                            context = context, enabled = enable, style = terminalLauncherStyle)
                        coroutineScope.launch { authPrefs.setTerminalLauncherEnabled(enable) }
                    }) })
                1 -> DsAnchoredChoiceRow(stringResource(R.string.agclio_ui_icon_style), listOf(
                    DsSegmentOption(ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM, "AntiTerm"),
                    DsSegmentOption(ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX, "Termux")
                ), terminalLauncherStyle, ::setTerminalStyle)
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

@Composable
private fun AppearanceDetailRow(
    title: String, value: String, expanded: Boolean, onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        DsSettingsRow(title, trailingText = value, onClick = onToggle, trailing = {
            Icon(if (expanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        })
        DsExpandableContent(expanded) {
            Column(
                Modifier.fillMaxWidth().padding(
                    start = AntiGemDesign.spacing.lg,
                    end = AntiGemDesign.spacing.lg,
                    bottom = AntiGemDesign.spacing.sm
                )
            ) {
                DsHairlineDivider()
                Spacer(Modifier.height(AntiGemDesign.spacing.xs))
                content()
            }
        }
    }
}

/** Both shortcut editors share ordering and selection UI; the floating switcher keeps at least one item. */
@Composable
private fun AppearanceShortcutList(items: List<String>, onSetItems: (List<String>) -> Unit, floating: Boolean) {
    val available = listOf(if (floating) "chat" else "newchat", "ide", "terminal", "notes", "files", "run")
    val current = items.filter { it in available }
    val displayed = current + available.filterNot { it in current }
    fun move(index: Int, target: Int) {
        if (index !in current.indices || target !in current.indices) return
        val next = current.toMutableList()
        val value = next.removeAt(index)
        next.add(target, value)
        onSetItems(next)
    }
    displayed.forEach { id ->
        val checked = id in current
        val label = when (id) {
            "chat" -> stringResource(R.string.review_ui_item_chat)
            "newchat" -> stringResource(R.string.review_ui_item_new_chat)
            "ide" -> "IDE"
            "terminal" -> stringResource(R.string.review_ui_item_terminal)
            "notes" -> stringResource(R.string.review_ui_item_notes)
            "files" -> stringResource(R.string.agclio_ui_files)
            "run" -> stringResource(R.string.agclio_ui_run)
            else -> id
        }
        val icon = when (id) {
            "newchat" -> Icons.Outlined.AddComment
            "ide" -> DsRoundedIcons.Code
            "terminal" -> DsRoundedIcons.Terminal
            "notes" -> Icons.Outlined.EditNote
            "files" -> DsRoundedIcons.FolderOpen
            "run" -> Icons.Outlined.PlayCircle
            else -> DsRoundedIcons.Chat
        }
        val order = current.indexOf(id)
        val contentColor = MaterialTheme.colorScheme.onSurface
        val moveTint = MaterialTheme.colorScheme.onSurface
        val disabledMoveTint = moveTint.copy(alpha = AntiGemDesign.alpha.disabled)
        val canToggle = !checked || !floating || current.size > 1
        key(id) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(value = checked, enabled = canToggle, role = Role.Checkbox) { select ->
                        if (select) onSetItems(current + id)
                        else if (!floating || current.size > 1) onSetItems(current.filterNot { it == id })
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(AntiGemDesign.spacing.sm))
                Text(
                    text = label,
                    style = AntiGemDesign.typography.rowTitle,
                    color = contentColor,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (checked) {
                    val canMoveUp = order > 0
                    val canMoveDown = order < current.lastIndex
                    DsIconButton(
                        icon = DsRoundedIcons.Up,
                        label = stringResource(R.string.settings_dialog_move_up),
                        onClick = { move(order, order - 1) },
                        enabled = canMoveUp,
                        tint = if (canMoveUp) moveTint else disabledMoveTint
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.Down,
                        label = stringResource(R.string.settings_dialog_move_down),
                        onClick = { move(order, order + 1) },
                        enabled = canMoveDown,
                        tint = if (canMoveDown) moveTint else disabledMoveTint
                    )
                }
                DsCheckbox(
                    checked = checked,
                    onCheckedChange = null,
                    enabled = canToggle
                )
            }
        }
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
                cornerRadius = 16.dp, isDark = isDark
            ),
            shape = RoundedCornerShape(16.dp),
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
                contentPadding = PaddingValues(AntiGemDesign.spacing.xs),
                itemSpacing = AntiGemDesign.spacing.xxs,
                itemContentPadding = PaddingValues(horizontal = 2.dp, vertical = 7.dp),
                minItemHeight = AntiGemDesign.sizes.touchTarget,
                textStyle = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                onPreviewChange = { previewPreset = it }
            )
        }
    }
}

@Composable
private fun ChatInlineAccentSettings() {
    val selected by ChatDisplayPrefs.inlineAccent.collectAsState()
    val isDark = isAppInDarkTheme()
    val options = ChatInlineAccent.entries.map { accent ->
        accent to stringResource(when (accent) {
            ChatInlineAccent.BLUE -> R.string.agclio_inline_accent_blue
            ChatInlineAccent.TEAL -> R.string.agclio_inline_accent_teal
            ChatInlineAccent.INDIGO -> R.string.agclio_inline_accent_indigo
            ChatInlineAccent.SKY -> R.string.agclio_inline_accent_sky
            ChatInlineAccent.MONO -> R.string.agclio_inline_accent_mono
        })
    }
    SettingsSegments(options, selected, ChatDisplayPrefs::setInlineAccent)
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.lg),
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        CompositionLocalProvider(ai.antigem.ui.components.LocalChatInlineAccent provides Color(selected.argb(isDark))) {
            ai.antigem.ui.components.FormattedInlineText(
                text = stringResource(R.string.agclio_inline_accent_preview),
                modifier = Modifier.padding(AntiGemDesign.spacing.md)
            )
        }
    }
}
