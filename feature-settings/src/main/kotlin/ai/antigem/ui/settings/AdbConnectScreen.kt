package ai.antigem.ui.settings

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.designsystem.DsSettingsGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import ai.antigem.ui.designsystem.DsLogPanel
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
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay

internal val Amber: Color get() = AppColors.warning

@Composable
fun AdbConnectScreen(cardBg: Color) {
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
    val wirelessReady = devOptionsOn && wirelessOn
    var page by remember { mutableStateOf<String?>(null) }
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = AuthPreferences.currentRemoteMode)
    var showManualConnect by remember(remoteMode) { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        StatusCard(state, cardBg)

        state.message?.let { msg ->
            DsHintBanner(
                text = msg,
                icon = if (state.isError) DsRoundedIcons.Error else DsRoundedIcons.Success,
                tone = if (state.isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS,
                actionLabel = stringResource(R.string.browser_screen_dismiss),
                onAction = AdbConnectManager::clearMessage
            )
        }

        DevToolMenu(listOf(
            DevToolEntry("ADB 工具", DsRoundedIcons.Terminal,
                if (installed) "已安装" else if (state.adbBroken != null) "需修复" else "未安装", installed) { page = "ADB 工具" },
            DevToolEntry("无线调试", DsRoundedIcons.Network,
                when { wirelessOn -> "已开启"; devOptionsOn -> "开发者选项已开 · 待开启无线调试"; else -> "未开启" },
                wirelessOn) { page = "无线调试" },
            DevToolEntry("设备配对", DsRoundedIcons.Link, if (state.pairedOnce) "已配对" else "未配对", state.pairedOnce) { page = "设备配对" }
        ), cardBg)

        // Connection actions are separate from optional inputs and persistent preferences.
        StepCard(
            stringResource(R.string.agy_cloud_ui_connect),
            if (connected != null) stringResource(R.string.connection_status_connected) else null,
            cardBg
        ) {
            when {
                state.busy != null -> {
                    DsLoadingRow(state.busy.orEmpty())
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        onClick = AdbConnectManager::cancelConnect,
                        kind = DsButtonKind.SECONDARY
                    )
                }
                connected != null -> DsButton(
                    text = stringResource(R.string.agy_cloud_ui_disconnect),
                    onClick = AdbConnectManager::disconnectAll,
                    kind = DsButtonKind.SECONDARY
                )
                else -> DsButton(
                    text = stringResource(if (remoteMode) R.string.settings_form_adb_connect_server else R.string.settings_form_adb_connect_phone),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = installed,
                    onClick = { AdbConnectManager.connect(null) }
                )
            }
            DsSettingsRow(
                title = stringResource(if (remoteMode) R.string.settings_form_adb_server_port else R.string.settings_form_adb_connect_other),
                icon = DsRoundedIcons.Network,
                showChevron = true,
                enabled = installed && state.busy == null,
                onClick = { showManualConnect = true }
            )
        }
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.adb_connect_screen_reconnect_automatically),
                trailing = {
                    DsSwitch(checked = state.autoReconnect, onCheckedChange = AdbConnectManager::setAutoReconnect)
                }
            )
        }
        SettingsSectionTitle("设备（${state.devices.size}）")
        if (state.devices.isEmpty()) {
            SettingsContentCard { ai.antigem.ui.designsystem.DsEmptyState(icon = DsRoundedIcons.Device, title = "暂无连接设备") }
        } else ai.antigem.ui.designsystem.DsSettingsGroup(state.devices.size, containerColor = cardBg) { index ->
            val device = state.devices[index]
            DsSettingsRow(title = device.serial, icon = DsRoundedIcons.Device, trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsStatusPill(device.state, if (device.state == "device") DsStatusTone.SUCCESS else DsStatusTone.WARNING)
                    DsIconButton(icon = DsRoundedIcons.Disconnected, label = stringResource(R.string.agy_cloud_ui_disconnect),
                        onClick = { AdbConnectManager.disconnect(device.serial) })
                }
            })
        }

    }
    if (showManualConnect) {
        AdbManualConnectForm(
            manualHost = state.host.takeUnless { it == AdbConnectManager.DEFAULT_HOST }.orEmpty(),
            serverMode = remoteMode,
            busy = state.busy != null,
            onDismiss = { showManualConnect = false }
        )
    }
    page?.let { selected ->
        SettingsSubPage(title = selected, onBack = { page = null }) {
            when (selected) {
                "ADB 工具" -> {
        // Step 1: adb in the terminal
        StepCard(
            stringResource(R.string.adb_connect_screen_install_adb),
            if (installed) stringResource(R.string.claude_settings_screen_installed) else if (state.adbBroken != null) stringResource(R.string.adb_connect_screen_broken) else null,
            cardBg,
            badgeColor = if (installed) QuotaGreen else AppColors.danger
        ) {
            when {
                state.adbInstalled == null -> DsLoadingRow(stringResource(R.string.adb_connect_screen_checking_the_terminal_for_adb))
                installed && !state.installing -> Mono(state.adbVersion ?: "adb")
                state.adbBroken != null && !state.installing -> {
                    DsHintBanner(text = stringResource(R.string.adb_connect_screen_adb_is_installed_but_can_t_start), tone = DsStatusTone.DANGER)
                    Mono(state.adbBroken!!)
                    Hint(stringResource(R.string.adb_connect_screen_usually_a_library_it_needs_such_as))
                    DsButton(
                        text = stringResource(R.string.adb_connect_screen_repair_adb),
                        onClick = AdbConnectManager::installAdb
                    )
                }
                !state.installing && AdbConnectManager.inChroot -> {
                    // the Ubuntu chroot is the phone's runtime: its agents use Ubuntu's adb
                    Hint("Ubuntu chroot 里还没装 adb。这里会安装 Ubuntu 的 adb 和 fastboot 包：以你的用户身份运行，不需要 sudo（USB / OTG 设备同样适用）。")
                    DsButton(
                        text = "安装 adb 和 fastboot",
                        onClick = AdbConnectManager::installAdb
                    )
                }
                !state.installing -> {
                    Hint(stringResource(R.string.adb_connect_screen_adb_isn_t_installed_in_the_terminal))
                    DsButton(
                        text = stringResource(R.string.adb_connect_screen_install_android_tools),
                        onClick = AdbConnectManager::installAdb
                    )
                }
            }
            if (state.installing) {
                ComponentTransferProgress(label = stringResource(R.string.component_transfer_adb))
            }
            if (state.installLog.isNotEmpty()) DevToolLog(state.installLog)
            state.installError?.let {
                DsHintBanner(text = it, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
            }
        }


                }
                "无线调试" -> {
        // Step 2: Wireless debugging
        StepCard(stringResource(R.string.adb_connect_screen_turn_on_wireless_debugging), if (wirelessReady) "已开启" else null, cardBg) {
            if (!AdbConnectManager.isWirelessDebuggingSupported()) {
                Hint(stringResource(R.string.adb_connect_screen_wireless_debugging_needs_android_11_or_newer))
                return@StepCard
            }
            CheckRow("开发者选项", devOptionsOn)
            CheckRow("无线调试", wirelessOn)
            if (!devOptionsOn || !wirelessOn) {
                Hint(
                    if (!devOptionsOn) stringResource(R.string.adb_connect_screen_open_about_phone_and_tap_build_number)
                    else stringResource(R.string.adb_connect_screen_in_developer_options_turn_on_wireless_debugging)
                )
            }
            if (!wirelessReady) {
                DsButton(
                    text = if (devOptionsOn) stringResource(R.string.adb_connect_screen_open_wireless_debugging) else stringResource(R.string.adb_connect_screen_open_about_phone),
                    onClick = { AdbConnectManager.openWirelessDebuggingSettings(context) },
                    kind = DsButtonKind.SECONDARY
                )
            }
        }


                }
                "设备配对" -> {
        // Step 3: one-time pairing through the notification
        StepCard(stringResource(R.string.adb_connect_screen_pair_this_device), if (state.pairedOnce) stringResource(R.string.adb_connect_screen_paired) else stringResource(R.string.adb_connect_screen_once), cardBg, badgeColor = if (state.pairedOnce) QuotaGreen else Amber) {
            PairingSteps()
            if (!notificationsOn) {
                DsHintBanner(
                    text = stringResource(R.string.adb_connect_screen_notifications_are_off_for_antigem_the_pairing),
                    icon = DsRoundedIcons.NotificationsOff,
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
            PairingStatus(state.pairing)
            val pairingActive = state.pairing !is Pairing.Idle && state.pairing !is Pairing.Paired
            Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                if (pairingActive) {
                    DsButton(
                        text = stringResource(R.string.chat_input_bar_stop),
                        onClick = { AdbConnectManager.stopPairing(context) },
                        kind = DsButtonKind.SECONDARY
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


                }
            }
        }
    }
}

@Composable
private fun StatusCard(state: AdbConnectManager.State, cardBg: Color) {
    val connected = state.connectedDevice
    val busy = state.busy
    val (tint, title, subtitle) = when {
        state.adbBroken != null -> Triple(MaterialTheme.colorScheme.error, "ADB 无法启动", "点下方「修复 ADB」")
        state.adbInstalled == false -> Triple(Amber, "未安装 ADB", "在下方安装即可开始")
        connected != null -> Triple(QuotaGreen, "已连接", connected.serial)
        busy != null -> Triple(MaterialTheme.colorScheme.onSurfaceVariant, "连接中…", busy)
        else -> Triple(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), "未连接",
            if (state.pairedOnce) "打开无线调试即可连接" else "配对一次，之后即可连接")
    }
    ai.antigem.ui.designsystem.DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(title = "ADB", subtitle = subtitle, icon = DsRoundedIcons.Device,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DsStatusPill(label = title, dotColor = tint)
                    DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh),
                        onClick = { AdbConnectManager.refreshAndConnect() }, enabled = !state.refreshing, loading = state.refreshing)
                }
            })
    }
}

@Composable
internal fun StepCard(
    title: String,
    badge: String?,
    cardBg: Color,
    badgeColor: Color = QuotaGreen,
    content: @Composable ColumnScope.() -> Unit
) {
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                badge?.let { DsStatusPill(label = it, dotColor = badgeColor) }
            }
            content()
        }
    }
}

@Composable
private fun PairingSteps() {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
        DsDisclosureHeader(title = "配对步骤", expanded = expanded, onToggle = { expanded = !expanded }, compact = true)
        DsExpandableContent(expanded = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                listOf(
                    "点「开始配对」。会出现一条通知，并打开无线调试。",
                    "点「使用配对码配对设备」。",
                    "下拉通知栏，把 6 位配对码填进 Agclio 的通知里。",
                ).forEachIndexed { i, text -> Hint("${i + 1}. $text") }
                DsHintBanner(text = stringResource(R.string.adb_connect_screen_stay_in_settings_while_you_do_this),
                    tone = DsStatusTone.WARNING)
            }
        }
    }
}

@Composable
private fun PairingStatus(pairing: Pairing) {
    when (pairing) {
        Pairing.Idle -> return
        Pairing.Searching -> DsLoadingRow("正在等待配对弹窗…")
        is Pairing.Ready -> DsHintBanner(text = "已在端口 ${pairing.port} 找到配对弹窗。请在通知里输入配对码。", icon = DsRoundedIcons.About, tone = DsStatusTone.NEUTRAL)
        is Pairing.InProgress -> DsLoadingRow(stringResource(R.string.settings_form_adb_pairing_port, pairing.port))
        Pairing.Paired -> DsHintBanner(text = "已配对。这台手机上不用再做一次了。", icon = DsRoundedIcons.Success, tone = DsStatusTone.SUCCESS)
        is Pairing.Failed -> DsHintBanner(text = pairing.message, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
    }
}

@Composable
private fun AdbManualConnectForm(
    manualHost: String,
    serverMode: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit
) {
    var host by remember { mutableStateOf(manualHost) }
    var port by remember { mutableStateOf("") }
    var attempted by remember { mutableStateOf(false) }
    val hostValid = serverMode || AdbConnectManager.validManualHost(host)
    val validPort = AdbConnectManager.parsePort(port)
    val submit = {
        attempted = true
        if (!busy && hostValid && validPort != null) {
            AdbConnectManager.connectManually(host, validPort)
            onDismiss()
        }
    }
    SettingsFormDialog(
        title = stringResource(if (serverMode) R.string.settings_form_adb_server_port else R.string.settings_form_adb_connect_other),
        onDismiss = onDismiss,
        footer = {
            DsButton(
                text = stringResource(R.string.agy_cloud_ui_connect),
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                onClick = submit
            )
        }
    ) {
        if (!serverMode) DsTextField(
            value = host,
            onValueChange = { host = it.trim() },
            label = stringResource(R.string.settings_form_adb_host),
            placeholder = "192.168.1.20",
            isError = attempted && !hostValid,
            supportingText = stringResource(R.string.settings_form_adb_host_error).takeIf { attempted && !hostValid },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)
        )
        DsTextField(
            value = port,
            onValueChange = { port = it.filter { c -> c in '0'..'9' }.take(5) },
            label = stringResource(R.string.settings_form_adb_connect_port),
            supportingText = stringResource(
                if (attempted && validPort == null) R.string.settings_form_adb_port_error
                else R.string.settings_form_adb_connect_port_hint
            ),
            isError = attempted && validPort == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() })
        )
    }
}

@Composable
private fun ManualPairing(enabled: Boolean) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    DsSettingsRow(
        title = stringResource(R.string.adb_connect_screen_pair_manually_instead),
        icon = DsRoundedIcons.Link,
        showChevron = true,
        enabled = enabled,
        onClick = { open = true }
    )
    if (open) {
        var port by remember { mutableStateOf("") }
        var code by remember { mutableStateOf("") }
        val validPort = AdbConnectManager.parsePort(port)
        val canPair = enabled && validPort != null && code.length == 6
        val submit = {
            if (canPair && validPort != null) {
                AdbConnectManager.pairManually(context, validPort, code)
                open = false
            }
        }
        SettingsFormDialog(
            title = stringResource(R.string.adb_connect_screen_pair_manually_instead),
            onDismiss = { open = false },
            footer = {
                DsButton(
                    text = stringResource(R.string.adb_connect_screen_pair),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canPair,
                    onClick = submit
                )
            }
        ) {
            Hint(stringResource(R.string.adb_connect_screen_use_this_on_a_split_screen_or))
            DsTextField(
                value = port,
                onValueChange = { port = it.filter { c -> c in '0'..'9' }.take(5) },
                label = stringResource(R.string.settings_form_adb_pair_port),
                isError = port.isNotEmpty() && validPort == null,
                supportingText = stringResource(R.string.settings_form_adb_port_error).takeIf { port.isNotEmpty() && validPort == null },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next)
            )
            DsTextField(
                value = code,
                onValueChange = { code = it.filter { c -> c in '0'..'9' }.take(6) },
                label = stringResource(R.string.settings_form_adb_pair_code),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() })
            )
        }
    }
}

@Composable
internal fun CheckRow(label: String, on: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (on) DsRoundedIcons.Success else DsRoundedIcons.CircleMinus, null,
            tint = if (on) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f), modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(AntiGemDesign.spacing.sm))
        Text(label, style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
        Text(if (on) "已开启" else stringResource(R.string.adb_connect_screen_off), style = AntiGemDesign.typography.rowSubtitle, color = if (on) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Pill(text: String, color: Color) {
    DsStatusPill(label = text, dotColor = color)
}

@Composable
internal fun Hint(text: String) =
    Text(text, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun Mono(text: String) = Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)) {
    Text(text, style = AntiGemDesign.typography.codeInline, modifier = Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.sm))
}

@Composable
internal fun LogBox(lines: List<String>) {
    DsLogPanel(lines = lines, maxHeight = 180.dp)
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
            icon = DsRoundedIcons.Skills,
            onClick = onClick
        )
    }
}

/** A guide section uses the same surface and typography as other settings pages. */
@Composable
internal fun FeatureGuideSection(title: String, vararg paragraphs: String) {
    DsGroupedCard {
        Column(Modifier.padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            DsSectionHeader(title)
            paragraphs.forEach { Hint(it) }
        }
    }
}

/** Full-screen V1 guide dialog reusing DsPageFrame + DsTopBar + DsGroupedCard. */
@Composable
internal fun FeatureGuideDialog(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    DsModalDialog(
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
                    .bouncyVerticalScroll(scrollState).navigationBarsPadding()
                    .padding(SettingsDesign.PageGutter),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md),
                content = content
            )
        }
    }
}
