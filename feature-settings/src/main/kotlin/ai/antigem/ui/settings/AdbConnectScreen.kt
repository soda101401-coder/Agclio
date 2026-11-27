package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.adb.AdbConnectManager.Pairing
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay

internal val Amber: Color get() = AppColors.warning

@Composable
fun AdbConnectScreen(cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { AdbConnectManager.init(context) }
    val state by AdbConnectManager.state.collectAsState()

    // System settings can change while the user is away in Developer options; keep them live
    var devOptionsOn by remember { mutableStateOf(AdbConnectManager.isDeveloperOptionsOn(context)) }
    var wirelessOn by remember { mutableStateOf(AdbConnectManager.isWirelessDebuggingOn(context)) }
    var notificationsOn by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    LaunchedEffect(Unit) {
        AdbConnectManager.refreshAndConnect()
        var tick = 0
        while (true) {
            delay(1500)
            devOptionsOn = AdbConnectManager.isDeveloperOptionsOn(context)
            wirelessOn = AdbConnectManager.isWirelessDebuggingOn(context)
            notificationsOn = NotificationManagerCompat.from(context).areNotificationsEnabled()
            val s = AdbConnectManager.state.value
            if (++tick % 4 == 0 && s.adbInstalled == true && s.busy == null && !s.installing) AdbConnectManager.refresh(quiet = true)
        }
    }

    val installed = state.adbInstalled == true
    val connected = state.connectedDevice

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        StatusCard(state, cardBg, cardBorder)

        state.message?.let { msg ->
            DsHintBanner(
                text = msg,
                icon = if (state.isError) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                tone = if (state.isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS,
                actionLabel = stringResource(R.string.browser_screen_dismiss),
                onAction = AdbConnectManager::clearMessage
            )
        }

        // Step 1: adb in the terminal
        StepCard(
            1,
            stringResource(R.string.adb_connect_screen_install_adb),
            if (installed) stringResource(R.string.claude_settings_screen_installed) else if (state.adbBroken != null) stringResource(R.string.adb_connect_screen_broken) else null,
            cardBg,
            cardBorder,
            badgeColor = if (installed) QuotaGreen else AppColors.danger
        ) {
            when {
                state.adbInstalled == null -> DsLoadingRow(stringResource(R.string.adb_connect_screen_checking_the_terminal_for_adb))
                installed && !state.installing -> Mono(state.adbVersion ?: "adb")
                state.adbBroken != null && !state.installing -> {
                    Text(stringResource(R.string.adb_connect_screen_adb_is_installed_but_can_t_start), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                    Mono(state.adbBroken!!)
                    Hint(stringResource(R.string.adb_connect_screen_usually_a_library_it_needs_such_as))
                    DsButton(
                        text = stringResource(R.string.adb_connect_screen_repair_adb),
                        onClick = AdbConnectManager::installAdb,
                        leadingIcon = Icons.Outlined.Build
                    )
                }
                !state.installing && AdbConnectManager.inChroot -> {
                    // the Ubuntu chroot is the phone's runtime: its agents use Ubuntu's adb
                    Hint("Ubuntu chroot 里还没装 adb。这里会安装 Ubuntu 的 adb 和 fastboot 包：以你的用户身份运行，不需要 sudo（USB / OTG 设备同样适用）。")
                    DsButton(
                        text = "安装 adb 和 fastboot",
                        onClick = AdbConnectManager::installAdb,
                        leadingIcon = DsRoundedIcons.Download
                    )
                }
                !state.installing -> {
                    Hint(stringResource(R.string.adb_connect_screen_adb_isn_t_installed_in_the_terminal))
                    DsButton(
                        text = stringResource(R.string.adb_connect_screen_install_android_tools),
                        onClick = AdbConnectManager::installAdb,
                        leadingIcon = DsRoundedIcons.Download
                    )
                }
            }
            if (state.installing) {
                DsLoadingRow(state.installLog.lastOrNull { !it.startsWith("$") } ?: stringResource(R.string.claude_login_dialog_starting))
            }
            if (state.installLog.isNotEmpty()) LogBox(state.installLog)
            state.installError?.let {
                DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER)
            }
        }

        // Step 2: Wireless debugging
        val wirelessReady = devOptionsOn && wirelessOn
        StepCard(2, stringResource(R.string.adb_connect_screen_turn_on_wireless_debugging), if (wirelessReady) "已开启" else null, cardBg, cardBorder) {
            if (!AdbConnectManager.isWirelessDebuggingSupported()) {
                Hint(stringResource(R.string.adb_connect_screen_wireless_debugging_needs_android_11_or_newer))
                return@StepCard
            }
            CheckRow("开发者选项", devOptionsOn)
            CheckRow("无线调试", wirelessOn)
            Hint(
                when {
                    !devOptionsOn -> stringResource(R.string.adb_connect_screen_open_about_phone_and_tap_build_number)
                    !wirelessOn -> stringResource(R.string.adb_connect_screen_in_developer_options_turn_on_wireless_debugging)
                    else -> stringResource(R.string.adb_connect_screen_ready_wireless_debugging_uses_a_new_port)
                }
            )
            if (!wirelessReady) {
                DsButton(
                    text = if (devOptionsOn) stringResource(R.string.adb_connect_screen_open_wireless_debugging) else stringResource(R.string.adb_connect_screen_open_about_phone),
                    onClick = { AdbConnectManager.openWirelessDebuggingSettings(context) },
                    kind = DsButtonKind.OUTLINE
                )
            }
        }

        // Step 3: one-time pairing through the notification
        StepCard(3, stringResource(R.string.adb_connect_screen_pair_this_device), if (state.pairedOnce) stringResource(R.string.adb_connect_screen_paired) else stringResource(R.string.adb_connect_screen_once), cardBg, cardBorder, badgeColor = if (state.pairedOnce) QuotaGreen else Amber) {
            PairingSteps()
            if (!notificationsOn) {
                DsHintBanner(
                    text = stringResource(R.string.adb_connect_screen_notifications_are_off_for_antigem_the_pairing),
                    icon = Icons.Outlined.NotificationsOff,
                    tone = DsStatusTone.WARNING,
                    actionLabel = stringResource(R.string.adb_connect_screen_allow_notifications),
                    onAction = {
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null))
                        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }
                )
            }
            PairingStatus(state.pairing, state.host)
            val pairingActive = state.pairing !is Pairing.Idle && state.pairing !is Pairing.Paired
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pairingActive) {
                    DsButton(
                        text = stringResource(R.string.chat_input_bar_stop),
                        onClick = { AdbConnectManager.stopPairing(context) },
                        kind = DsButtonKind.OUTLINE
                    )
                    DsButton(
                        text = stringResource(R.string.adb_connect_screen_open_wireless_debugging),
                        onClick = { AdbConnectManager.openWirelessDebuggingSettings(context) }
                    )
                } else {
                    DsButton(
                        text = if (state.pairedOnce) stringResource(R.string.adb_connect_screen_pair_again) else stringResource(R.string.adb_connect_screen_start_pairing),
                        enabled = installed && wirelessReady,
                        onClick = {
                            AdbConnectManager.startPairing(context)
                            AdbConnectManager.openWirelessDebuggingSettings(context)
                        }
                    )
                }
            }
            if (!installed || !wirelessReady) Hint(stringResource(R.string.adb_connect_screen_finish_the_steps_above_first))
            ManualPairing(enabled = installed && state.pairing !is Pairing.InProgress)
        }

        // Step 4: connect
        StepCard(4, stringResource(R.string.agy_cloud_ui_connect), if (connected != null) stringResource(R.string.connection_status_connected) else null, cardBg, cardBorder) {
            var host by remember(state.host) { mutableStateOf(state.host) }
            var port by remember { mutableStateOf("") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsTextField(
                    value = host,
                    onValueChange = { host = it.trim() },
                    label = "IP",
                    singleLine = true,
                    modifier = Modifier.weight(1.4f)
                )
                DsTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = stringResource(R.string.cloud_preview_port),
                    placeholder = stringResource(R.string.adb_connect_screen_auto),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
            Hint(stringResource(R.string.adb_connect_screen_leave_the_port_empty_to_find_it))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DsButton(
                    text = stringResource(R.string.agy_cloud_ui_connect),
                    enabled = installed && state.busy == null,
                    loading = state.busy != null,
                    onClick = { AdbConnectManager.setHost(host); AdbConnectManager.connect(port.toIntOrNull()) }
                )
                if (state.busy != null) {
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        onClick = AdbConnectManager::cancelConnect,
                        kind = DsButtonKind.OUTLINE
                    )
                } else if (connected != null) {
                    DsButton(
                        text = stringResource(R.string.agy_cloud_ui_disconnect),
                        onClick = AdbConnectManager::disconnectAll,
                        kind = DsButtonKind.OUTLINE
                    )
                }
            }
            state.busy?.let { DsLoadingRow(it) }
            DsHairlineDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.adb_connect_screen_reconnect_automatically), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    Hint(stringResource(R.string.adb_connect_screen_when_wireless_debugging_turns_on_again_for))
                }
                Spacer(Modifier.width(8.dp))
                DsSwitch(checked = state.autoReconnect, onCheckedChange = AdbConnectManager::setAutoReconnect)
            }
            if (state.devices.isNotEmpty()) {
                DsHairlineDivider()
                Text(stringResource(R.string.adb_connect_screen_devices), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                state.devices.forEach { device ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(device.serial, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        DsStatusPill(device.state, if (device.state == "device") DsStatusTone.SUCCESS else DsStatusTone.WARNING)
                        DsIconButton(
                            icon = Icons.Outlined.LinkOff,
                            label = stringResource(R.string.agy_cloud_ui_disconnect),
                            onClick = { AdbConnectManager.disconnect(device.serial) }
                        )
                    }
                }
            }
        }

        if (connected != null) {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.adb_connect_screen_use_it_in_the_terminal), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Mono("adb devices\nadb shell\nadb install app.apk")
                }
            }
        }
    }
}

@Composable
private fun StatusCard(state: AdbConnectManager.State, cardBg: Color, cardBorder: BorderStroke) {
    val connected = state.connectedDevice
    val busy = state.busy
    val (icon, tint, title, subtitle) = when {
        state.adbBroken != null -> Quad(Icons.Outlined.ErrorOutline, MaterialTheme.colorScheme.error, "ADB 无法启动", "点下方「修复 ADB」")
        state.adbInstalled == false -> Quad(DsRoundedIcons.Download, Amber, "未安装 ADB", "在下方安装即可开始")
        connected != null -> Quad(Icons.Outlined.PhonelinkSetup, QuotaGreen, "已连接", connected.serial)
        busy != null -> Quad(Icons.Outlined.Sync, MaterialTheme.colorScheme.primary, "连接中…", busy)
        else -> Quad(Icons.Outlined.PhonelinkErase, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), "未连接",
            if (state.pairedOnce) "打开无线调试即可连接" else "配对一次，之后即可连接")
    }
    DsGroupedCard(containerColor = cardBg) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(subtitle, fontSize = 12.sp, fontFamily = if (connected != null) FontFamily.Monospace else null,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.refreshing) CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
            else DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), onClick = { AdbConnectManager.refreshAndConnect() })
        }
    }
}

private data class Quad(val icon: ImageVector, val tint: Color, val title: String, val subtitle: String)

@Composable
internal fun StepCard(
    number: Int,
    title: String,
    badge: String?,
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke,
    badgeColor: Color = QuotaGreen,
    content: @Composable ColumnScope.() -> Unit
) {
    val done = badge != null && badgeColor == QuotaGreen
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(26.dp).clip(CircleShape)
                        .background(if (done) QuotaGreen else MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    if (done) Icon(DsRoundedIcons.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
                    else Text("$number", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.width(12.dp))
                Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                badge?.let { Pill(it, badgeColor) }
            }
            content()
        }
    }
}

@Composable
private fun PairingSteps() {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(
            "点「开始配对」。会出现一条通知，并打开无线调试。",
            "点「使用配对码配对设备」。",
            "下拉通知栏，把 6 位配对码填进 Agclio 的通知里。",
        ).forEachIndexed { i, text -> Hint("${i + 1}. $text") }
        Text(
            stringResource(R.string.adb_connect_screen_stay_in_settings_while_you_do_this),
            fontSize = 12.sp, color = Amber, fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PairingStatus(pairing: Pairing, host: String) {
    when (pairing) {
        Pairing.Idle -> return
        Pairing.Searching -> DsLoadingRow("正在等待配对弹窗…")
        is Pairing.Ready -> DsHintBanner(text = "已在端口 ${pairing.port} 找到配对弹窗。请在通知里输入配对码。", icon = DsRoundedIcons.About, tone = DsStatusTone.NEUTRAL)
        is Pairing.InProgress -> DsLoadingRow("正在与 $host:${pairing.port} 配对…")
        Pairing.Paired -> DsHintBanner(text = "已配对。这台手机上不用再做一次了。", icon = Icons.Outlined.CheckCircle, tone = DsStatusTone.SUCCESS)
        is Pairing.Failed -> DsHintBanner(text = pairing.message, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER)
    }
}

@Composable
private fun ManualPairing(enabled: Boolean) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var port by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    DsDisclosureHeader(
        title = if (open) stringResource(R.string.adb_connect_screen_hide_manual_pairing) else stringResource(R.string.adb_connect_screen_pair_manually_instead),
        expanded = open,
        onToggle = { open = !open },
        compact = true
    )
    DsExpandableContent(expanded = open) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
            Hint(stringResource(R.string.adb_connect_screen_use_this_on_a_split_screen_or))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = stringResource(R.string.cloud_preview_port),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                DsTextField(
                    value = code,
                    onValueChange = { code = it.filter(Char::isDigit).take(6) },
                    label = stringResource(R.string.code_block_code),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
            DsButton(
                text = stringResource(R.string.adb_connect_screen_pair),
                enabled = enabled && port.isNotEmpty() && code.length == 6,
                onClick = { AdbConnectManager.pairManually(context, port.toInt(), code) }
            )
        }
    }
}

@Composable
internal fun CheckRow(label: String, on: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (on) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
            tint = if (on) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f), modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(if (on) "已开启" else stringResource(R.string.adb_connect_screen_off), fontSize = 12.sp, color = if (on) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Pill(text: String, color: Color) {
    DsStatusPill(label = text, dotColor = color)
}

@Composable
internal fun Hint(text: String) =
    Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun Mono(text: String) = Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)) {
    Text(text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(10.dp))
}

@Composable
internal fun LogBox(lines: List<String>) {
    val scroll = rememberScrollState()
    LaunchedEffect(lines.size) { scroll.animateScrollTo(scroll.maxValue) }
    Box(
        Modifier.fillMaxWidth().heightIn(max = 180.dp).clip(RoundedCornerShape(AntiGemDesign.radii.sm))
            .background(AppColors.terminalBg).verticalScroll(scroll).padding(10.dp)
    ) {
        Text(lines.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = AppColors.editorText, lineHeight = 14.sp)
    }
}

/** Shared entry row for complex feature guides (per V1 copy & feature guide governance). */
@Composable
internal fun FeatureGuideRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    DsGroupedCard {
        DsSettingsRow(
            title = title,
            subtitle = subtitle,
            icon = Icons.Outlined.MenuBook,
            showChevron = true,
            onClick = onClick
        )
    }
}

/** Full-screen V1 guide dialog reusing DsPageFrame + DsTopBar + DsGroupedCard. */
@Composable
internal fun FeatureGuideDialog(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        val background = dsGroupedCanvasColor()
        if (window != null) {
            SideEffect {
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                WindowCompat.getInsetsController(window, view).apply {
                    val useDarkIcons = background.luminance() > 0.179f
                    isAppearanceLightStatusBars = useDarkIcons
                    isAppearanceLightNavigationBars = useDarkIcons
                }
            }
        }
        val scrollState = rememberScrollState()
        DsPageFrame(
            containerColor = background,
            insets = WindowInsets.safeDrawing,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.browser_screen_dismiss),
                    onNavigateBack = onDismiss,
                    scrolled = scrollState.value > 0
                )
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .bouncyVerticalScroll(scrollState)
                    .padding(SettingsDesign.PageGutter),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md),
                content = content
            )
        }
    }
}
