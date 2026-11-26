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
        initial = listOf("chat", "ide", "terminal", "browser", "notes", "files")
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
            title = stringResource(R.string.settings_dialog_color_theme),
            subtitle = "仅保留深色、浅色与跟随系统自动切换"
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
    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Chat top navigation style switch (Scheme 1 vs Scheme 2)
        val navCtx = LocalContext.current
        LaunchedEffect(navCtx) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(navCtx) }
        val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsState()
        ai.antigem.ui.designsystem.DsSectionHeader(
            title = "顶部导航风格",
            subtitle = "选择聊天页的 Agent 与工作区导航布局"
        )
        ai.antigem.ui.designsystem.DsGroupedCard {
            val navStyleOptions = remember {
                listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(
                        ai.antigem.data.preferences.ChatNavStyle.FLOATING_DROPDOWN,
                        "单行悬浮导航"
                    ),
                    ai.antigem.ui.designsystem.DsSegmentOption(
                        ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE,
                        "折叠胶囊 + 底部工作区"
                    )
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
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
        }

        // Chat display verbosity (moved here from chat top bar for a cleaner header)
        val displayPolicy by ai.antigem.data.preferences.ChatDisplayPrefs.policy.collectAsState()
        ai.antigem.ui.designsystem.DsSectionHeader(
            title = "消息显示模式",
            subtitle = "控制对话中工具调用、思考过程等过程信息的展示密度"
        )
        ai.antigem.ui.designsystem.DsGroupedCard {
            val displayModeOptions = remember {
                listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.CONCISE, "精简"),
                    ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.STANDARD, "标准"),
                    ai.antigem.ui.designsystem.DsSegmentOption(ai.antigem.domain.model.ChatDisplayMode.DETAILED, "详细")
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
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
        }
        ComposerGlowSettingsSection(cardBg = cardBg, cardBorder = cardBorder)

        // Font Scaling Section
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = stringResource(R.string.settings_dialog_chat_text_scaling, ((chatFontScale * 100).toInt()).toString()),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.settings_dialog_scales_messages_markdown_and_code_blocks),
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            if (chatFontScale != 1.0f) {
                TextButton(
                    onClick = { onSetChatFontScale(1.0f) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(stringResource(R.string.settings_dialog_reset_1_0x), fontSize = 12.sp, color = AppColors.primary)
                }
            }
        }

        SettingsGroupCard(color = cardBg) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("A", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                    Spacer(modifier = Modifier.width(10.dp))
                    Slider(
                        value = chatFontScale,
                        onValueChange = onSetChatFontScale,
                        valueRange = 0.75f..1.60f,
                        steps = 16,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = AppColors.primary,
                            activeTrackColor = AppColors.primary
                        )
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("A", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                }

                Spacer(modifier = Modifier.height(8.dp))

                val presets = remember {
                    listOf(
                        ai.antigem.ui.designsystem.DsSegmentOption(0.85f, "Small"),
                        ai.antigem.ui.designsystem.DsSegmentOption(1.00f, "Normal"),
                        ai.antigem.ui.designsystem.DsSegmentOption(1.15f, "Medium"),
                        ai.antigem.ui.designsystem.DsSegmentOption(1.30f, "Large"),
                        ai.antigem.ui.designsystem.DsSegmentOption(1.50f, "Huge")
                    )
                }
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
        }

        // Live Chat Message Preview Box (Directly under Chat Text Scaling)
        Text(
            text = stringResource(R.string.settings_dialog_live_preview),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = cardBg,
            border = cardBorder
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Simulated User message
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = AppColors.primary.copy(alpha = 0.15f)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_dialog_how_does_antigem_connect_to_agy_hub),
                            fontSize = (13 * chatFontScale).sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                // Simulated Assistant reply
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Start
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = stringResource(R.string.settings_dialog_antigem_connects_via_grpc_web_to_stream),
                                fontSize = (13 * chatFontScale).sp,
                                lineHeight = (18 * chatFontScale).sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        SettingsNumberMenu(
            title = "折叠已完成的工具步骤",
            selected = completedToolFoldMinimum,
            values = listOf(0) + (2..10),
            label = { if (it == 0) "关闭" else "$it 步起" },
            onSelect = onSetCompletedToolFoldMinimum
        )

        // Group Chats By Workspace Switch
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = stringResource(R.string.settings_dialog_group_chats_by_workspace),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_dialog_categorize_chat_history_in_drawer_under_workspace),
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                Switch(
                    checked = groupChatsByWorkspace,
                    onCheckedChange = onToggleGroupChatsByWorkspace,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = AppColors.primary
                    )
                )
            }
        }

        // Chat Header Icons Card: shortcut buttons in the chat's top bar, next to the project
        ChatHeaderIconsCard(
            items = chatHeaderItems,
            cardBg = cardBg,
            cardBorder = cardBorder,
            onSetItems = onSetChatHeaderItems
        )

        // Floating App Switcher Card
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.settings_dialog_floating_app_switcher),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_dialog_the_floating_pill_across_the_whole_app),
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                Spacer(modifier = Modifier.height(14.dp))

                // Layout Orientation Selector
                Text(
                    text = stringResource(R.string.settings_dialog_layout_orientation),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(6.dp))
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

                Spacer(modifier = Modifier.height(14.dp))

                // Auto-Collapse Timeout Selector
                Text(
                    text = stringResource(R.string.settings_dialog_auto_collapse_timeout),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.settings_dialog_automatically_collapses_into_a_small_arrow_handle),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                )
                Spacer(modifier = Modifier.height(6.dp))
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

                Spacer(modifier = Modifier.height(14.dp))

                // Customize Items Order & Visibility
                Text(
                    text = stringResource(R.string.settings_dialog_customize_icons_order),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(6.dp))

                val allAvailable = listOf("chat", "ide", "terminal", "browser", "notes", "files", "run")
                val currentItems = floatingSwitcherItems.toMutableList()
                val displayedList = currentItems + allAvailable.filterNot { currentItems.contains(it) }

                displayedList.forEach { itemId ->
                    val isEnabled = currentItems.contains(itemId)
                    val itemLabel = when (itemId) {
                        "chat" -> stringResource(R.string.review_ui_item_chat)
                        "ide" -> stringResource(R.string.review_ui_item_ide)
                        "terminal" -> stringResource(R.string.review_ui_item_terminal)
                        "browser" -> stringResource(R.string.review_ui_item_browser)
                        "notes" -> stringResource(R.string.review_ui_item_notes)
                        "files" -> stringResource(R.string.review_ui_item_files)
                        "run" -> stringResource(R.string.review_ui_item_run)
                        else -> itemId
                    }
                    val itemIcon = when (itemId) {
                        "chat" -> Icons.Outlined.ChatBubbleOutline
                        "ide" -> Icons.Outlined.Code
                        "terminal" -> Icons.Outlined.Terminal
                        "browser" -> Icons.Outlined.Language
                        "notes" -> Icons.Outlined.EditNote
                        "files" -> Icons.Outlined.FolderOpen
                        "run" -> Icons.Outlined.PlayCircle
                        else -> Icons.Outlined.ChatBubbleOutline
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = isEnabled,
                                    onCheckedChange = { checked ->
                                        val updated = if (checked) {
                                            currentItems + itemId
                                        } else {
                                            if (currentItems.size > 1) currentItems.filter { it != itemId } else currentItems
                                        }
                                        onSetFloatingSwitcherItems(updated)
                                    },
                                    colors = CheckboxDefaults.colors(checkedColor = AppColors.primary),
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Icon(itemIcon, contentDescription = null, tint = if (isEnabled) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = itemLabel,
                                    fontSize = 12.sp,
                                    color = if (isEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                )
                            }

                            if (isEnabled) {
                                val itemOrderIndex = currentItems.indexOf(itemId)
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    IconButton(
                                        onClick = {
                                            if (itemOrderIndex > 0) {
                                                val copy = currentItems.toMutableList()
                                                val temp = copy[itemOrderIndex]
                                                copy[itemOrderIndex] = copy[itemOrderIndex - 1]
                                                copy[itemOrderIndex - 1] = temp
                                                onSetFloatingSwitcherItems(copy)
                                            }
                                        },
                                        enabled = itemOrderIndex > 0,
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Outlined.ExpandLess, contentDescription = stringResource(R.string.settings_dialog_move_up), modifier = Modifier.size(16.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            if (itemOrderIndex < currentItems.size - 1) {
                                                val copy = currentItems.toMutableList()
                                                val temp = copy[itemOrderIndex]
                                                copy[itemOrderIndex] = copy[itemOrderIndex + 1]
                                                copy[itemOrderIndex + 1] = temp
                                                onSetFloatingSwitcherItems(copy)
                                            }
                                        },
                                        enabled = itemOrderIndex < currentItems.size - 1,
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Outlined.ExpandMore, contentDescription = stringResource(R.string.settings_dialog_move_down), modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Reset Position Button
                OutlinedButton(
                    onClick = onResetFloatingSwitcherPosition,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AppColors.primary)
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.settings_dialog_reset_screen_position_to_right_center), fontSize = 12.sp)
                }
            }
        }

        // Standalone Terminal Launcher Icon & Style Settings (PackageManager as source of truth)
        val context = LocalContext.current
        var isTerminalLauncherEnabled by remember(context) {
            mutableStateOf(ai.antigem.data.preferences.TerminalLauncherManager.isLauncherEnabled(context))
        }
        var terminalLauncherStyle by remember(context) {
            mutableStateOf(ai.antigem.data.preferences.TerminalLauncherManager.getLauncherStyle(context))
        }
        val coroutineScope = rememberCoroutineScope()

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = stringResource(R.string.settings_dialog_separate_terminal_app_icon),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_dialog_show_a_dedicated_terminal_icon_on_your),
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                    Switch(
                        checked = isTerminalLauncherEnabled,
                        onCheckedChange = { enable ->
                            isTerminalLauncherEnabled = enable
                            ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                                context = context,
                                enabled = enable,
                                style = terminalLauncherStyle
                            )
                            coroutineScope.launch {
                                authPrefs.setTerminalLauncherEnabled(enable)
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppColors.primary
                        )
                    )
                }

                AnimatedVisibility(
                    visible = isTerminalLauncherEnabled,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                    ) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)
                        )

                        Text(
                            text = stringResource(R.string.settings_dialog_launcher_icon_name_style),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                            modifier = Modifier.padding(bottom = 8.dp)
                        )

                        // Option 1: AntiTerm
                        val isAntiTerm = terminalLauncherStyle == ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isAntiTerm) AppColors.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                            border = BorderStroke(
                                1.dp,
                                if (isAntiTerm) AppColors.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    terminalLauncherStyle = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM
                                    ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                                        context = context,
                                        enabled = true,
                                        style = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM
                                    )
                                    coroutineScope.launch {
                                        authPrefs.setTerminalLauncherStyle(ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM)
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    ai.antigem.ui.components.AppIconImage(
                                        contentDescription = "AntiTerm",
                                        modifier = Modifier.matchParentSize()
                                    )
                                }

                                Spacer(modifier = Modifier.width(10.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "AntiTerm",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_dialog_modern_antigem_styled_icon_name),
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    )
                                }

                                RadioButton(
                                    selected = isAntiTerm,
                                    onClick = {
                                        terminalLauncherStyle = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM
                                        ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                                            context = context,
                                            enabled = true,
                                            style = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM
                                        )
                                        coroutineScope.launch {
                                            authPrefs.setTerminalLauncherStyle(ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM)
                                        }
                                    },
                                    colors = RadioButtonDefaults.colors(selectedColor = AppColors.primary)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Option 2: Termux Classic
                        val isTermux = terminalLauncherStyle == ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isTermux) AppColors.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                            border = BorderStroke(
                                1.dp,
                                if (isTermux) AppColors.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    terminalLauncherStyle = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX
                                    ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                                        context = context,
                                        enabled = true,
                                        style = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX
                                    )
                                    coroutineScope.launch {
                                        authPrefs.setTerminalLauncherStyle(ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX)
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color.Black)
                                        .padding(3.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    androidx.compose.foundation.Image(
                                        painter = androidx.compose.ui.res.painterResource(id = ai.antigem.core.resources.R.drawable.ic_termux_foreground),
                                        contentDescription = "Termux",
                                        modifier = Modifier.size(24.dp)
                                    )
                                }

                                Spacer(modifier = Modifier.width(10.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Termux",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_dialog_classic_prompt_icon_name),
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    )
                                }

                                RadioButton(
                                    selected = isTermux,
                                    onClick = {
                                        terminalLauncherStyle = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX
                                        ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                                            context = context,
                                            enabled = true,
                                            style = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX
                                        )
                                        coroutineScope.launch {
                                            authPrefs.setTerminalLauncherStyle(ai.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX)
                                        }
                                    },
                                    colors = RadioButtonDefaults.colors(selectedColor = AppColors.primary)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


/** Picks which shortcut icons the chat's top bar shows (none is fine) and their order, like the floating switcher. */
@Composable
private fun ChatHeaderIconsCard(
    items: List<String>,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSetItems: (List<String>) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        border = cardBorder,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.settings_dialog_chat_header_icons),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.settings_dialog_shortcut_buttons_in_the_chat_s_top),
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Spacer(modifier = Modifier.height(10.dp))

            val allAvailable = listOf("newchat", "ide", "terminal", "browser", "notes", "files", "run")
            val currentItems = items.filter { it in allAvailable }
            val displayedList = currentItems + allAvailable.filterNot { currentItems.contains(it) }

            displayedList.forEach { itemId ->
                val isEnabled = currentItems.contains(itemId)
                val itemLabel = when (itemId) {
                    "newchat" -> stringResource(R.string.review_ui_item_new_chat)
                    "ide" -> stringResource(R.string.review_ui_item_ide)
                    "terminal" -> stringResource(R.string.review_ui_item_terminal)
                    "browser" -> stringResource(R.string.review_ui_item_browser)
                    "notes" -> stringResource(R.string.review_ui_item_notes)
                    "files" -> stringResource(R.string.review_ui_item_files)
                    "run" -> stringResource(R.string.review_ui_item_run)
                    else -> itemId
                }
                val itemIcon = when (itemId) {
                    "newchat" -> Icons.Outlined.AddComment
                    "ide" -> Icons.Outlined.Code
                    "terminal" -> Icons.Outlined.Terminal
                    "browser" -> Icons.Outlined.Language
                    "notes" -> Icons.Outlined.EditNote
                    "files" -> Icons.Outlined.FolderOpen
                    "run" -> Icons.Outlined.PlayCircle
                    else -> Icons.Outlined.AddComment
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = isEnabled,
                                onCheckedChange = { checked ->
                                    onSetItems(if (checked) currentItems + itemId else currentItems.filter { it != itemId })
                                },
                                colors = CheckboxDefaults.colors(checkedColor = AppColors.primary),
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(itemIcon, contentDescription = null, tint = if (isEnabled) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = itemLabel,
                                fontSize = 12.sp,
                                color = if (isEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                            )
                        }

                        if (isEnabled) {
                            val index = currentItems.indexOf(itemId)
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                IconButton(
                                    onClick = {
                                        if (index > 0) {
                                            val copy = currentItems.toMutableList()
                                            copy[index] = copy[index - 1].also { copy[index - 1] = copy[index] }
                                            onSetItems(copy)
                                        }
                                    },
                                    enabled = index > 0,
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(Icons.Outlined.ExpandLess, contentDescription = stringResource(R.string.settings_dialog_move_up), modifier = Modifier.size(16.dp))
                                }
                                IconButton(
                                    onClick = {
                                        if (index < currentItems.size - 1) {
                                            val copy = currentItems.toMutableList()
                                            copy[index] = copy[index + 1].also { copy[index + 1] = copy[index] }
                                            onSetItems(copy)
                                        }
                                    },
                                    enabled = index < currentItems.size - 1,
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(Icons.Outlined.ExpandMore, contentDescription = stringResource(R.string.settings_dialog_move_down), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}


/**
 * Settings → Appearance card for selecting the chat composer's active-run border glow palette.
 * Shows a live preview pill and extensible preset chips (including multi-color blends & off).
 */
@Composable
private fun ComposerGlowSettingsSection(
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    LaunchedEffect(context) {
        ai.antigem.data.preferences.ComposerGlowPrefs.init(context)
    }
    val config by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "输入框运行流光",
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = "仅在 Agent 运行或生成回复时点亮输入框边框，空闲时保持极简静态边框。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = cardBg,
            border = cardBorder
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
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
                            text = if (config.isEnabled) "运行中预览 · 流光已开启" else "运行中预览 · 已关闭",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val activeLabel = ai.antigem.data.preferences.ComposerGlowPrefs.presets
                            .firstOrNull { it.id == config.presetId }?.label ?: "自定义"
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
    }
}
