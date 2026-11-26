@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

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
import ai.antigem.data.local.LocalEnvironmentManager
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
    val completedToolFoldMinimum by authPrefs.completedToolFoldMinimum.collectAsState(initial = 0)
    val chatFontScale by authPrefs.chatFontScale.collectAsState(initial = 1.0f)
    val groupChatsByWorkspace by authPrefs.groupChatsByWorkspace.collectAsState(initial = false)
    val floatingSwitcherOrientation by authPrefs.floatingSwitcherOrientation.collectAsState(initial = "VERTICAL")
    val floatingSwitcherItems by authPrefs.floatingSwitcherItems.collectAsState(
        initial = listOf("chat", "ide", "terminal", "notes", "files")
    )
    val floatingSwitcherAutoCollapseSec by authPrefs.floatingSwitcherAutoCollapseSec.collectAsState(initial = 0)
    val chatHeaderItems by authPrefs.chatHeaderItems.collectAsState(initial = listOf("newchat"))

    AppearanceSubScreen(
        authPrefs = authPrefs,
        completedToolFoldMinimum = completedToolFoldMinimum,
        onSetCompletedToolFoldMinimum = { minimum ->
            settingsWriteScope.launch { authPrefs.saveCompletedToolFoldMinimum(minimum) }
        },
        chatFontScale = chatFontScale,
        groupChatsByWorkspace = groupChatsByWorkspace,
        floatingSwitcherOrientation = floatingSwitcherOrientation,
        floatingSwitcherItems = floatingSwitcherItems,
        floatingSwitcherAutoCollapseSec = floatingSwitcherAutoCollapseSec,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSetChatFontScale = { scale ->
            settingsWriteScope.launch { authPrefs.saveChatFontScale(scale) }
        },
        onToggleGroupChatsByWorkspace = { enabled ->
            settingsWriteScope.launch { authPrefs.saveGroupChatsByWorkspace(enabled) }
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
        ai.antigem.ui.designsystem.DsSectionHeader(
            title = stringResource(R.string.settings_dialog_color_theme)
        )

        val themes = listOf(
            Triple("SYSTEM", stringResource(R.string.review_ui_theme_system), Icons.Outlined.BrightnessAuto),
            Triple("LIGHT", stringResource(R.string.review_ui_theme_light), Icons.Outlined.LightMode),
            Triple("DARK", stringResource(R.string.review_ui_theme_dark), Icons.Outlined.DarkMode)
        )
        val themeIcons = remember(themes) { themes.associate { it.first to it.third } }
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
            Box(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                ai.antigem.ui.designsystem.DsSlidingSelector(
                    style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                    options = themeOptions,
                    selected = normalizedThemeMode,
                    onSelect = onSetThemeMode,
                    equalWidth = true,
                    contentPadding = PaddingValues(4.dp),
                    itemSpacing = 4.dp,
                    itemContentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    minItemHeight = 42.dp
                ) { option, _, contentColor ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        themeIcons[option.value]?.let { icon ->
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Text(
                            text = option.label,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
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
    completedToolFoldMinimum: Int,
    onSetCompletedToolFoldMinimum: (Int) -> Unit,
    chatFontScale: Float,
    groupChatsByWorkspace: Boolean,
    floatingSwitcherOrientation: String,
    floatingSwitcherItems: List<String>,
    floatingSwitcherAutoCollapseSec: Int,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSetChatFontScale: (Float) -> Unit,
    onToggleGroupChatsByWorkspace: (Boolean) -> Unit,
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
    val displayPolicy by ai.antigem.data.preferences.ChatDisplayPrefs.policy.collectAsState()
    LaunchedEffect(navCtx) { ai.antigem.data.preferences.ComposerGlowPrefs.init(navCtx) }
    val glow by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsState()
    val glowLabel = ai.antigem.data.preferences.ComposerGlowPrefs.presets.firstOrNull { it.id == glow.presetId }?.label ?: stringResource(R.string.agclio_ui_custom)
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
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        options = navStyleOptions,
                        selected = navStyle,
                        onSelect = { style ->
                            ai.antigem.data.preferences.ChatNavStylePrefs.setStyle(navCtx, style)
                        },
                        equalWidth = true,
                        contentPadding = PaddingValues(4.dp),
                        itemSpacing = 4.dp,
                        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
                        minItemHeight = 40.dp,
                        textStyle = MaterialTheme.typography.labelMedium.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    )
                }
                1 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_message_display)) {
                    val displayModeOptions = listOf(
                            ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.CONCISE, stringResource(R.string.agclio_ui_display_concise)),
                            ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.STANDARD, stringResource(R.string.agclio_ui_display_standard)),
                            ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.DETAILED, stringResource(R.string.agclio_ui_display_detailed))
                        )
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        options = displayModeOptions,
                        selected = displayPolicy.mode,
                        onSelect = { mode -> ai.antigem.data.preferences.ChatDisplayPrefs.setMode(mode) },
                        equalWidth = true,
                        contentPadding = PaddingValues(4.dp),
                        itemSpacing = 4.dp,
                        itemContentPadding = PaddingValues(horizontal = 10.dp, vertical = 9.dp),
                        minItemHeight = 40.dp,
                        textStyle = MaterialTheme.typography.labelMedium.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    )
                }
                2 -> AppearanceInlineControl(stringResource(R.string.agclio_ui_chat_font), "${(chatFontScale * 100).toInt()}%") {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("A", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                            Spacer(modifier = Modifier.width(10.dp))
                            DsSlider(
                                value = chatFontScale,
                                onValueChange = onSetChatFontScale,
                                valueRange = 0.75f..1.60f,
                                steps = 16,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text("A", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        val presets = listOf(
                                ai.antigem.ui.designsystem.DsSegmentOption(0.85f, stringResource(R.string.agclio_ui_font_small)),
                                ai.antigem.ui.designsystem.DsSegmentOption(1.00f, stringResource(R.string.agclio_ui_display_standard)),
                                ai.antigem.ui.designsystem.DsSegmentOption(1.15f, stringResource(R.string.agclio_ui_font_medium)),
                                ai.antigem.ui.designsystem.DsSegmentOption(1.30f, stringResource(R.string.agclio_ui_font_large)),
                                ai.antigem.ui.designsystem.DsSegmentOption(1.50f, stringResource(R.string.agclio_ui_font_huge))
                            )
                        val activePresetScale = presets.firstOrNull { kotlin.math.abs(chatFontScale - it.value) < 0.04f }?.value ?: -1f
                        ai.antigem.ui.designsystem.DsSlidingSelector(
                            style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                            options = presets,
                            selected = activePresetScale,
                            onSelect = onSetChatFontScale,
                            equalWidth = true,
                            contentPadding = PaddingValues(3.dp),
                            itemSpacing = 2.dp,
                            itemContentPadding = PaddingValues(horizontal = 4.dp, vertical = 7.dp),
                            minItemHeight = 34.dp,
                            textStyle = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        )
                    }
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
                3 -> DsAnchoredChoiceRow(stringResource(R.string.agclio_ui_fold_tool_steps), (listOf(0) + (2..10)).map {
                    DsSegmentOption(it, if (it == 0) stringResource(R.string.agclio_ui_off) else stringResource(R.string.agclio_ui_fold_from_steps, it))
                }, completedToolFoldMinimum, onSetCompletedToolFoldMinimum)
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_ui_chat))
        DsSettingsGroup(3, containerColor = cardBg) { index ->
            when (index) {
                0 -> AppearanceDetailRow(stringResource(R.string.agclio_ui_running_glow), glowLabel, opened == "glow", { toggle("glow") }) {
                    ComposerGlowSettingsSection(glow)
                }
                1 -> DsSettingsRow(stringResource(R.string.settings_dialog_group_chats_by_workspace),
                    trailing = { DsSwitch(groupChatsByWorkspace, onToggleGroupChatsByWorkspace) })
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
                                imageVector = if (option.value == "VERTICAL") Icons.Outlined.ExpandLess else Icons.Outlined.ChevronRight,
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
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        options = timeouts,
                        selected = floatingSwitcherAutoCollapseSec,
                        onSelect = onSetFloatingSwitcherAutoCollapseSec,
                        equalWidth = true,
                        contentPadding = PaddingValues(3.dp),
                        itemSpacing = 2.dp,
                        itemContentPadding = PaddingValues(horizontal = 4.dp, vertical = 7.dp),
                        minItemHeight = 34.dp,
                        textStyle = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    )

                }
                2 -> AppearanceDetailRow(stringResource(R.string.agclio_ui_icon_order), stringResource(R.string.agclio_ui_item_count, floatingSwitcherItems.size), opened == "floatingIcons", { toggle("floatingIcons") }) {
                    AppearanceShortcutList(floatingSwitcherItems, onSetFloatingSwitcherItems, floating = true)
                }
                3 -> DsSettingsRow(stringResource(R.string.agclio_ui_reset_floating_position), icon = Icons.Outlined.Refresh, onClick = onResetFloatingSwitcherPosition)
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
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        })
        DsExpandableContent(expanded) {
            Column(Modifier.fillMaxWidth().padding(
                start = AntiGemDesign.spacing.lg, end = AntiGemDesign.spacing.lg, bottom = AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), content = content)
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
            "ide" -> Icons.Outlined.Code
            "terminal" -> Icons.Outlined.Terminal
            "notes" -> Icons.Outlined.EditNote
            "files" -> Icons.Outlined.FolderOpen
            "run" -> Icons.Outlined.PlayCircle
            else -> Icons.Outlined.ChatBubbleOutline
        }
        val order = current.indexOf(id)
        DsSettingsRow(label, icon = icon, trailing = {
            if (checked) {
                IconButton({ move(order, order - 1) }, enabled = order > 0) {
                    Icon(Icons.Outlined.ExpandLess, stringResource(R.string.settings_dialog_move_up))
                }
                IconButton({ move(order, order + 1) }, enabled = order < current.lastIndex) {
                    Icon(Icons.Outlined.ExpandMore, stringResource(R.string.settings_dialog_move_down))
                }
            }
            DsCheckbox(checked, { select ->
                if (select) onSetItems(current + id)
                else if (!floating || current.size > 1) onSetItems(current.filterNot { it == id })
            }, enabled = !checked || !floating || current.size > 1)
        })
    }
}

/**
 * Settings → Appearance card for selecting the chat composer's active-run border glow palette.
 * Shows a live preview pill and extensible preset chips (including multi-color blends & off).
 */
@Composable
private fun ComposerGlowSettingsSection(config: ai.antigem.data.preferences.ComposerGlowConfig) {
    val isDark = isAppInDarkTheme()
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
        // Live preview of the selected running glow border
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .composerActiveBorderGlow(
                    active = config.isEnabled,
                    config = config,
                    cornerRadius = 16.dp,
                    isDark = isDark
                ),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.background,
            border = if (config.isEnabled) null else BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (config.isEnabled) stringResource(R.string.agclio_ui_glow_preview) else stringResource(R.string.agclio_ui_glow_preview_off),
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val activeLabel = ai.antigem.data.preferences.ComposerGlowPrefs.presets
                    .firstOrNull { it.id == config.presetId }?.label ?: stringResource(R.string.agclio_ui_custom)
                Text(
                    text = activeLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        // Preset palette chips
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ai.antigem.data.preferences.ComposerGlowPrefs.presets.forEach { preset ->
                val selected = config.presetId == preset.id
                Surface(
                    onClick = { ai.antigem.data.preferences.ComposerGlowPrefs.selectPreset(preset.id) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) dsHighContrastFill() else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (selected) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurface
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (preset.argbColors.size >= 2) {
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(
                                        androidx.compose.ui.graphics.Brush.linearGradient(
                                            preset.argbColors.map { Color(it) }
                                        )
                                    )
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Block,
                                contentDescription = null,
                                tint = if (selected) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        Text(
                            text = preset.label,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}
