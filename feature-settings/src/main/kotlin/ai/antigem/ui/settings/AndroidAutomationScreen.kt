package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.theme.QuotaGreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android Automation has no on/off switch: it is "on" once the user grants the Accessibility service here,
 * and the android_automation_mcp server refuses to connect until then.
 */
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
            else -> Triple(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), "未允许", "授予下面的权限即可使用")
        }
        SettingsGroupCard(color = cardBg) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.TouchApp, null, tint = tint, modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        }

        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.error.copy(alpha = 0.08f)) {
            Row(Modifier.padding(14.dp)) {
                Icon(Icons.Outlined.WarningAmber, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    "这会让 AI 智能体完全控制你的手机：它们能读取屏幕上的所有内容（包括你能看到的" +
                        "消息和密码）、点击、输入，以及打开或卸载应用。只有信任所连接的智能体时才开启，并留意它们的操作。",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                )
            }
        }

        // 1. Accessibility service (required)
        StepCard(1, stringResource(R.string.android_automation_screen_accessibility_service), if (running) stringResource(R.string.app_permissions_dialog_allowed) else stringResource(R.string.app_permissions_dialog_required), cardBg, cardBorder, badgeColor = if (running) QuotaGreen else Amber) {
            Hint(stringResource(R.string.android_automation_screen_reads_the_screen_taps_swipes_types_and))
            CheckRow("AntiGem Android 自动化", running)
            if (!running) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { AndroidAutomation.openAccessibilitySettings(context) }) { Text(stringResource(R.string.android_automation_screen_open_accessibility)) }
                    if (adbDevice != null) OutlinedButton(
                        enabled = !enabling,
                        onClick = {
                            enablingViaAdb = true; adbError = null
                            scope.launch {
                                AndroidAutomation.enableViaAdb(context).onFailure { adbError = it.message }
                                enablingViaAdb = false
                            }
                        }
                    ) { Text(if (enablingViaAdb) stringResource(R.string.android_automation_screen_turning_on) else stringResource(R.string.android_automation_screen_turn_on_with_adb)) }
                }
                Hint(shizuku.label)
                when (shizuku) {
                    ShizukuAutomation.Status.UNAUTHORIZED -> OutlinedButton(onClick = {
                        shizukuError = ShizukuAutomation.requestPermission().exceptionOrNull()?.message
                    }) { Text("授予 Shizuku 权限") }
                    ShizukuAutomation.Status.READY -> OutlinedButton(
                        enabled = !enabling,
                        onClick = {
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
                    ) { Text(if (enablingViaShizuku) "正在开启…" else "通过 Shizuku 开启") }
                    else -> Unit
                }
                OutlinedButton(
                    enabled = !enabling,
                    onClick = {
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
                ) { Text(if (enablingViaRoot) "正在开启…" else "通过 Root 开启") }
                shizukuError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                adbError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                Surface(shape = RoundedCornerShape(10.dp), color = Amber.copy(alpha = 0.1f)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.android_automation_screen_switch_greyed_out_or_restricted_setting), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Android 13 及以上会限制从文件安装的应用。打开应用信息，点右上角 ⋮ → 允许受限设置，" +
                                "然后开启服务。或者连接 ADB，用「通过 ADB 开启」。",
                            fontSize = 12.sp
                        )
                        TextButton(contentPadding = PaddingValues(0.dp), onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }) { Text(stringResource(R.string.android_automation_screen_open_app_info)) }
                    }
                }
            } else {
                OutlinedButton(onClick = { AndroidAutomation.openAccessibilitySettings(context) }) { Text(stringResource(R.string.android_automation_screen_turn_off_in_accessibility)) }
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
        StepCard(3, stringResource(R.string.android_automation_screen_adb_optional), if (adbDevice != null) stringResource(R.string.connection_status_connected) else stringResource(R.string.android_automation_screen_optional), cardBg, cardBorder,
            badgeColor = if (adbDevice != null) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) {
            Hint(stringResource(R.string.android_automation_screen_adds_what_accessibility_can_t_do_pressing))
            CheckRow("ADB 已连接", adbDevice != null)
            adbDevice?.let { Text(it.serial, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            if (adbDevice == null) OutlinedButton(onClick = onOpenAdbConnect) { Text(stringResource(R.string.android_automation_screen_open_adb_connect)) }
        }

        // Next step
        SettingsGroupCard(color = cardBg) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.android_automation_screen_then_add_the_mcp), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                Hint("在「设置 → MCP 服务器（Antigravity）」或「Claude Code → MCP 服务器」里，点「Android 自动化」预设。" +
                    "在这里允许无障碍服务之前，服务器会拒绝连接，并告诉智能体缺了什么。")
                Text(AndroidAutomation.tools().let { t -> (0 until t.length()).joinToString(" · ") { t.getJSONObject(it).getString("name").removePrefix("android_") } },
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
        }
    }
}
