package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android Automation has no on/off switch: it is "on" once the user grants the Accessibility service here,
 * and the android_automation_mcp server refuses to connect until then.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AndroidAutomationScreen(cardBg: Color, cardBorder: BorderStroke, onOpenAdbConnect: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { AdbConnectManager.init(context); AdbConnectManager.refresh() }
    val adb by AdbConnectManager.state.collectAsState()

    var running by remember { mutableStateOf(AndroidAutomation.isServiceRunning()) }
    var enabledInSettings by remember { mutableStateOf(AndroidAutomation.isServiceEnabledInSettings(context)) }
    var shizuku by remember { mutableStateOf(ShizukuAutomation.status()) }
    LaunchedEffect(Unit) {
        while (true) {
            running = AndroidAutomation.isServiceRunning()
            enabledInSettings = AndroidAutomation.isServiceEnabledInSettings(context)
            shizuku = ShizukuAutomation.status()
            delay(1000)
        }
    }
    var enablingViaAdb by remember { mutableStateOf(false) }
    var enablingViaShizuku by remember { mutableStateOf(false) }
    var shizukuError by remember { mutableStateOf<String?>(null) }
    var adbError by remember { mutableStateOf<String?>(null) }
    var enablingViaRoot by remember { mutableStateOf(false) }
    var pendingEnableAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showGuide by remember { mutableStateOf(false) }
    val enabling = enablingViaAdb || enablingViaShizuku || enablingViaRoot
    val adbDevice = adb.connectedDevice

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Status
        val (tint, title, subtitle) = when {
            running -> Triple(QuotaGreen, "已允许", "拥有 Android 自动化 MCP 的智能体可以控制这台手机")
            enabledInSettings -> Triple(Amber, "未运行", "服务已开启，但 Android 还没启动它。关掉再打开试试。")
            else -> Triple(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), "未允许", "授予下面的无障碍权限即可使用")
        }
        DsGroupedCard(containerColor = cardBg) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.TouchApp, null, tint = tint, modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        DsHintBanner(
            text = "授予无障碍权限后，连接了 Android 自动化 MCP 的智能体将能读取屏幕内容（含消息、密码等）、点击、输入，以及打开或卸载应用。仅在你信任所连接的智能体时开启。",
            icon = Icons.Outlined.WarningAmber,
            tone = DsStatusTone.DANGER
        )

        // 1. Accessibility service (required)
        StepCard(
            1,
            stringResource(R.string.android_automation_screen_accessibility_service),
            if (running) stringResource(R.string.app_permissions_dialog_allowed) else stringResource(R.string.app_permissions_dialog_required),
            cardBg,
            cardBorder,
            badgeColor = if (running) QuotaGreen else Amber
        ) {
            Hint(stringResource(R.string.android_automation_screen_reads_the_screen_taps_swipes_types_and))
            CheckRow("Agclio Android 自动化", running)
            if (!running) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DsButton(
                        text = stringResource(R.string.android_automation_screen_open_accessibility),
                        onClick = { pendingEnableAction = { AndroidAutomation.openAccessibilitySettings(context) } }
                    )
                    if (adbDevice != null) {
                        DsButton(
                            text = if (enablingViaAdb) stringResource(R.string.android_automation_screen_turning_on) else stringResource(R.string.android_automation_screen_turn_on_with_adb),
                            enabled = !enabling,
                            loading = enablingViaAdb,
                            kind = DsButtonKind.OUTLINE,
                            onClick = {
                                pendingEnableAction = {
                                    enablingViaAdb = true; adbError = null
                                    scope.launch {
                                        AndroidAutomation.enableViaAdb(context).onFailure { adbError = it.message }
                                        enablingViaAdb = false
                                    }
                                }
                            }
                        )
                    }
                    when (shizuku) {
                        ShizukuAutomation.Status.UNAUTHORIZED -> DsButton(
                            text = "授予 Shizuku 权限",
                            kind = DsButtonKind.OUTLINE,
                            onClick = { shizukuError = ShizukuAutomation.requestPermission().exceptionOrNull()?.message }
                        )
                        ShizukuAutomation.Status.READY -> DsButton(
                            text = if (enablingViaShizuku) "正在开启…" else "通过 Shizuku 开启",
                            enabled = !enabling,
                            loading = enablingViaShizuku,
                            kind = DsButtonKind.OUTLINE,
                            onClick = {
                                pendingEnableAction = {
                                    enablingViaShizuku = true
                                    shizukuError = null
                                    scope.launch {
                                        try {
                                            val result = ShizukuAutomation.enable(context)
                                            shizukuError = if (result.isSuccess) {
                                                AndroidAutomation.awaitAccessibilityEnabled(context).exceptionOrNull()?.let {
                                                    "Android 未开启无障碍服务，请在系统设置中确认。"
                                                }
                                            } else {
                                                result.exceptionOrNull()?.message ?: "无法通过 Shizuku 开启无障碍服务。"
                                            }
                                        } finally {
                                            enablingViaShizuku = false
                                        }
                                    }
                                }
                            }
                        )
                        else -> Unit
                    }
                    DsButton(
                        text = if (enablingViaRoot) "正在开启…" else "通过 Root 开启",
                        enabled = !enabling,
                        loading = enablingViaRoot,
                        kind = DsButtonKind.OUTLINE,
                        onClick = {
                            pendingEnableAction = {
                                enablingViaRoot = true
                                adbError = null
                                scope.launch {
                                    try {
                                        AndroidAutomation.enableViaRoot(context).onFailure { adbError = it.message }
                                    } finally {
                                        enablingViaRoot = false
                                    }
                                }
                            }
                        }
                    )
                }
                Hint(shizuku.label)
                shizukuError?.let { DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER) }
                adbError?.let { DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER) }
                DsHintBanner(
                    text = "Android 13+ 若开关灰显（受限设置），请点「应用信息」→ 右上角 ⋮ → 允许受限设置，或通过 ADB / Shizuku 开启。",
                    icon = Icons.Outlined.Info,
                    tone = DsStatusTone.WARNING,
                    actionLabel = stringResource(R.string.android_automation_screen_open_app_info),
                    onAction = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                )
            } else {
                DsButton(
                    text = stringResource(R.string.android_automation_screen_turn_off_in_accessibility),
                    onClick = { AndroidAutomation.openAccessibilitySettings(context) },
                    kind = DsButtonKind.OUTLINE
                )
            }
        }

        // 2. Screenshots come with the service on Android 11+
        val screenshots = AndroidAutomation.canTakeScreenshots()
        StepCard(2, stringResource(R.string.android_automation_screen_screenshots), if (screenshots && running) stringResource(R.string.app_permissions_dialog_allowed) else null, cardBg, cardBorder) {
            Hint(
                if (screenshots) stringResource(R.string.android_automation_screen_included_with_the_accessibility_service_apps_that)
                else stringResource(R.string.android_automation_screen_android_10_and_older_can_t_take)
            )
        }

        // 3. ADB (optional)
        StepCard(
            3,
            stringResource(R.string.android_automation_screen_adb_optional),
            if (adbDevice != null) stringResource(R.string.connection_status_connected) else stringResource(R.string.android_automation_screen_optional),
            cardBg,
            cardBorder,
            badgeColor = if (adbDevice != null) QuotaGreen else AppColors.textSecondary
        ) {
            Hint(stringResource(R.string.android_automation_screen_adds_what_accessibility_can_t_do_pressing))
            CheckRow("ADB 已连接", adbDevice != null)
            adbDevice?.let { Mono(it.serial) }
            if (adbDevice == null) {
                DsButton(
                    text = stringResource(R.string.android_automation_screen_open_adb_connect),
                    onClick = onOpenAdbConnect,
                    kind = DsButtonKind.OUTLINE
                )
            }
        }

        FeatureGuideRow(
            title = "Android 自动化使用指南",
            subtitle = "MCP 接入方式、可用工具列表与受限设置排查",
            onClick = { showGuide = true }
        )
    }

    pendingEnableAction?.let { action ->
        DsConfirmDialog(
            title = "授予 Android 自动化权限？",
            message = "开启无障碍服务后，已接入 Android 自动化 MCP 的智能体将获得本机屏幕读取（包含聊天消息、验证码和密码）及点击、输入、安装/卸载应用等操作能力。\n\n你可以随时在系统无障碍设置中关闭该服务。",
            confirmLabel = "继续开启",
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingEnableAction = null
                action()
            },
            onDismiss = { pendingEnableAction = null }
        )
    }

    if (showGuide) {
        FeatureGuideDialog(title = "Android 自动化使用指南", onDismiss = { showGuide = false }) {
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("接入智能体（MCP）", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("在「设置 → MCP 服务器（Antigravity）」或「Claude Code → MCP 服务器」中点击「Android」预设即可添加。未开启无障碍服务前，MCP 服务器会拒绝连接并提示缺失权限。")
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("可用工具", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    val toolNames = remember {
                        AndroidAutomation.tools().let { t ->
                            (0 until t.length()).joinToString(" · ") { t.getJSONObject(it).getString("name").removePrefix("android_") }
                        }
                    }
                    Mono(toolNames)
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("权限与排查", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("• Android 13+ 侧载安装的应用默认受限：前往系统「应用信息 → 右上角 ⋮ → 允许受限设置」后再开启无障碍服务。")
                    Hint("• 截图功能依赖 Android 11+ 无障碍截图能力，受 FLAG_SECURE 保护的页面无法截取。")
                    Hint("• 可选连接 ADB 以补充无障碍无法执行的系统按键或 shell 操作。")
                }
            }
        }
    }
}
