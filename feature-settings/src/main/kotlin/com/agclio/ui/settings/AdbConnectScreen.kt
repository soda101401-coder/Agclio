package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.adb.AdbConnectManager
import com.agclio.data.adb.AdbConnectManager.Pairing
import com.agclio.data.adb.AdbDeviceInventory
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsDisclosureHeader
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInlineHint
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsSpacedColumn
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarExpandButton
import com.agclio.ui.designsystem.DsTopBarExpandCard
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val Amber: Color get() = AppColors.warning

private enum class AdbConnectPage(@StringRes val titleRes: Int) {
    TOOLS(R.string.adb_connect_screen_tools),
    WIRELESS(R.string.adb_connect_screen_wireless),
    PAIRING(R.string.adb_connect_screen_device_pairing),
}

@Composable
fun AdbConnectScreen(cardBg: Color, onOpenServers: () -> Unit = {}) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { AdbConnectManager.init(context) }
    val state by AdbConnectManager.state.collectAsStateWithLifecycle()

    // System settings can change while the user is away in Developer options; keep them live
    var devOptionsOn by remember { mutableStateOf(AdbConnectManager.isDeveloperOptionsOn(context)) }
    var wirelessOn by remember { mutableStateOf(AdbConnectManager.isWirelessDebuggingOn(context)) }
    var notificationsOn by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            AdbConnectManager.refreshAndConnect()
            var tick = 0
            while (true) {
                devOptionsOn = AdbConnectManager.isDeveloperOptionsOn(context)
                wirelessOn = AdbConnectManager.isWirelessDebuggingOn(context)
                notificationsOn = NotificationManagerCompat.from(context).areNotificationsEnabled()
                delay(1500)
                val s = AdbConnectManager.state.value
                if (++tick % 4 == 0 && s.adbInstalled == true && s.busy == null && !s.installing) AdbConnectManager.refresh(quiet = true)
            }
        }
    }

    val installed = state.adbInstalled == true
    val deviceProbeFailed = state.deviceInventory == AdbDeviceInventory.Failed && !state.refreshing
    val connected = state.connectedDevice
    val wirelessReady = devOptionsOn && wirelessOn
    var page by remember { mutableStateOf<AdbConnectPage?>(null) }
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    var showConnectCard by remember(remoteMode) { mutableStateOf(false) }
    var showManualPairingCard by remember { mutableStateOf(false) }

    LaunchedEffect(connected != null) {
        if (connected != null) showConnectCard = false
    }

    DsSettingsSubPage {
        StatusCard(state, cardBg)
        if (!remoteMode) LinuxShizukuSettings(cardBg)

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
            DevToolEntry(
                stringResource(AdbConnectPage.TOOLS.titleRes),
                DsRoundedIcons.Terminal,
                stringResource(when {
                    installed -> R.string.agclio_shared_tool_ui_installed
                    state.adbBroken != null -> R.string.adb_connect_screen_needs_repair
                    state.adbInstalled == false -> R.string.android_dev_screen_not_installed
                    deviceProbeFailed -> R.string.adb_connect_ui_status_devices_unknown
                    else -> R.string.adb_connect_screen_checking_the_terminal_for_adb
                }),
                installed,
            ) { page = AdbConnectPage.TOOLS },
            DevToolEntry(
                stringResource(AdbConnectPage.WIRELESS.titleRes),
                DsRoundedIcons.Network,
                stringResource(when {
                    wirelessOn -> R.string.adb_connect_screen_wireless_on
                    devOptionsOn -> R.string.adb_connect_screen_wireless_waiting
                    else -> R.string.adb_connect_screen_wireless_off
                }),
                wirelessOn,
            ) { page = AdbConnectPage.WIRELESS },
            DevToolEntry(
                stringResource(AdbConnectPage.PAIRING.titleRes),
                DsRoundedIcons.Link,
                stringResource(if (state.pairedOnce) R.string.adb_connect_screen_paired else R.string.adb_connect_screen_unpaired),
                state.pairedOnce,
            ) { page = AdbConnectPage.PAIRING },
        ), cardBg)

        // Connection actions stay focused on active status; manual IP/port inputs expand from the section '+' button.
        val manualConnectTitle = stringResource(
            if (remoteMode) R.string.settings_form_adb_server_port else R.string.settings_form_adb_connect_other
        )
        DsSpacedColumn(verticalSpacing = AgclioDesign.spacing.sm) {
            DsSectionHeader(
                title = stringResource(R.string.agy_cloud_ui_connect),
                trailingAction = {
                    DsTopBarExpandButton(
                        expanded = showConnectCard,
                        onToggle = { showConnectCard = !showConnectCard },
                        contentDescription = manualConnectTitle,
                        enabled = installed && state.busy == null
                    )
                }
            )
            DsTopBarExpandCard(
                expanded = showConnectCard,
                title = manualConnectTitle,
                autoScrollToTop = false
            ) {
                AdbManualConnectForm(
                    manualHost = state.host.takeUnless { it == AdbConnectManager.DEFAULT_HOST }.orEmpty(),
                    serverMode = remoteMode,
                    busy = state.busy != null,
                    expanded = showConnectCard,
                    onCollapse = { showConnectCard = false }
                )
            }
            StepCard(
                null,
                if (connected != null) stringResource(R.string.connection_status_connected) else null,
                cardBg
            ) {
                when {
                    state.busy != null -> {
                        DsLoadingRow(state.busy.orEmpty())
                        DsButton(
                            text = stringResource(R.string.accounts_ui_cancel),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = AdbConnectManager::cancelConnect,
                            kind = DsButtonKind.SECONDARY
                        )
                    }
                    connected != null -> DsButton(
                        text = stringResource(R.string.agy_cloud_ui_disconnect),
                        modifier = Modifier.fillMaxWidth(),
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
            }
        }
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.adb_connect_screen_reconnect_automatically),
                trailing = {
                    DsSwitch(checked = state.autoReconnect, onCheckedChange = AdbConnectManager::setAutoReconnect)
                }
            )
        }
        val inventory = state.deviceInventory
        if (inventory != AdbDeviceInventory.Unavailable) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(
                    if (inventory is AdbDeviceInventory.Checked) stringResource(R.string.adb_connect_ui_device_count, inventory.devices.size)
                    else stringResource(R.string.adb_connect_ui_devices)
                )
                when (inventory) {
                    AdbDeviceInventory.Pending -> DsLoadingRow(stringResource(R.string.adb_connect_ui_checking_devices))
                    AdbDeviceInventory.Unavailable -> Unit
                    AdbDeviceInventory.Failed -> if (state.refreshing) {
                        DsLoadingRow(stringResource(R.string.adb_connect_ui_checking_devices))
                    } else AdbDeviceProbeError()
                    is AdbDeviceInventory.Checked -> if (inventory.devices.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Device,
                            title = stringResource(R.string.adb_connect_ui_no_devices),
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else DsSettingsGroup(inventory.devices.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                        val device = inventory.devices[index]
                        DsSettingsRow(title = device.serial, icon = DsRoundedIcons.Device, trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                DsStatusPill(device.state, if (device.state == "device") DsStatusTone.SUCCESS else DsStatusTone.WARNING)
                                DsIconButton(icon = DsRoundedIcons.Disconnected, label = stringResource(R.string.agy_cloud_ui_disconnect),
                                    onClick = { AdbConnectManager.disconnect(device.serial) })
                            }
                        })
                    }
                }
            }
        }

    }
    page?.let { selected ->
        SettingsSubPage(title = stringResource(selected.titleRes), onBack = { page = null }) {
            when (selected) {
                AdbConnectPage.TOOLS -> {
        // Step 1: adb in the terminal
        if (state.adbInstalled == null && deviceProbeFailed && !state.installing) {
            AdbDeviceProbeError()
        } else StepCard(
            stringResource(R.string.adb_connect_screen_install_adb),
            if (installed) stringResource(R.string.claude_settings_screen_installed) else if (state.adbBroken != null) stringResource(R.string.adb_connect_screen_broken) else null,
            cardBg,
            badgeColor = if (installed) QuotaGreen else AppColors.danger
        ) {
            when {
                state.adbInstalled == null -> DsLoadingRow(stringResource(R.string.adb_connect_screen_checking_the_terminal_for_adb))
                installed && !state.installing -> Mono(state.adbVersion ?: "adb")
                state.adbBroken != null && !state.installing -> {
                    DsInlineHint(text = stringResource(R.string.adb_connect_screen_adb_is_installed_but_can_t_start), tone = DsStatusTone.DANGER)
                    Hint(stringResource(R.string.adb_connect_screen_usually_a_library_it_needs_such_as))
                    Hint(stringResource(R.string.adb_connect_open_servers_hint))
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.github_prereq_open_servers_cta),
                        primaryLabel = stringResource(R.string.adb_connect_screen_repair_adb),
                        onSecondary = onOpenServers,
                        onPrimary = AdbConnectManager::installAdb,
                        modifier = Modifier.fillMaxWidth()
                    )
                    var diagExpanded by remember { mutableStateOf(false) }
                    DsDisclosureHeader(
                        title = stringResource(R.string.adb_connect_diagnostic_output_title),
                        expanded = diagExpanded,
                        onToggle = { diagExpanded = !diagExpanded },
                        compact = true
                    )
                    DsExpandableContent(expanded = diagExpanded) {
                        Mono(state.adbBroken!!)
                    }
                }
                !state.installing -> {
                    Hint(stringResource(R.string.adb_connect_screen_adb_isn_t_installed_in_the_terminal))
                    DsButton(
                        text = stringResource(R.string.adb_connect_screen_install_android_tools),
                        modifier = Modifier.fillMaxWidth(),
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
                AdbConnectPage.WIRELESS -> {
        // Step 2: Wireless debugging
        StepCard(stringResource(R.string.adb_connect_screen_turn_on_wireless_debugging), if (wirelessReady) stringResource(R.string.adb_connect_screen_wireless_on) else null, cardBg) {
            if (!AdbConnectManager.isWirelessDebuggingSupported()) {
                Hint(stringResource(R.string.adb_connect_screen_wireless_debugging_needs_android_11_or_newer))
                return@StepCard
            }
            CheckRow(stringResource(R.string.adb_connect_ui_developer_options), devOptionsOn)
            CheckRow(stringResource(R.string.adb_connect_screen_wireless), wirelessOn)
            if (!devOptionsOn || !wirelessOn) {
                Hint(
                    if (!devOptionsOn) stringResource(R.string.adb_connect_screen_open_about_phone_and_tap_build_number)
                    else stringResource(R.string.adb_connect_screen_in_developer_options_turn_on_wireless_debugging)
                )
            }
            if (!wirelessReady) {
                DsButton(
                    text = if (devOptionsOn) stringResource(R.string.adb_connect_screen_open_wireless_debugging) else stringResource(R.string.adb_connect_screen_open_about_phone),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { AdbConnectManager.openWirelessDebuggingSettings(context) },
                    kind = DsButtonKind.SECONDARY
                )
            }
        }


                }
                AdbConnectPage.PAIRING -> {
        // Step 3: one-time pairing through the notification
        StepCard(stringResource(R.string.adb_connect_screen_pair_this_device), if (state.pairedOnce) stringResource(R.string.adb_connect_screen_paired) else stringResource(R.string.adb_connect_screen_once), cardBg, badgeColor = if (state.pairedOnce) QuotaGreen else Amber) {
            PairingSteps()
            if (!notificationsOn) {
                DsHintBanner(
                    text = stringResource(R.string.adb_connect_screen_notifications_are_off_for_agclio_the_pairing),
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
            if (pairingActive) {
                DsActionPair(
                    secondaryLabel = stringResource(R.string.chat_input_bar_stop),
                    primaryLabel = stringResource(R.string.adb_connect_screen_open_wireless_debugging),
                    onSecondary = { AdbConnectManager.stopPairing(context) },
                    onPrimary = { AdbConnectManager.openWirelessDebuggingSettings(context) },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                DsButton(
                    text = if (state.pairedOnce) stringResource(R.string.adb_connect_screen_pair_again) else stringResource(R.string.adb_connect_screen_start_pairing),
                    enabled = installed && wirelessReady,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        AdbConnectManager.startPairing(context)
                        AdbConnectManager.openWirelessDebuggingSettings(context)
                    }
                )
            }
            if (!installed || !wirelessReady) Hint(stringResource(R.string.adb_connect_screen_finish_the_steps_above_first))
        }
        val manualPairEnabled = installed && state.pairing !is Pairing.InProgress
        val manualPairTitle = stringResource(R.string.adb_connect_screen_pair_manually_instead)
        DsSpacedColumn(verticalSpacing = AgclioDesign.spacing.sm) {
            DsSectionHeader(
                title = manualPairTitle,
                trailingAction = {
                    DsTopBarExpandButton(
                        expanded = showManualPairingCard,
                        onToggle = { showManualPairingCard = !showManualPairingCard },
                        contentDescription = manualPairTitle,
                        enabled = manualPairEnabled
                    )
                }
            )
            DsTopBarExpandCard(
                expanded = showManualPairingCard,
                title = manualPairTitle,
                autoScrollToTop = false
            ) {
                ManualPairingForm(
                    enabled = manualPairEnabled,
                    onCollapse = { showManualPairingCard = false }
                )
            }
        }


                }
            }
        }
    }
}

@Composable
private fun AdbDeviceProbeError() {
    DsHintBanner(
        text = stringResource(R.string.adb_connect_ui_devices_read_failed),
        icon = DsRoundedIcons.Error,
        tone = DsStatusTone.WARNING,
        actionLabel = stringResource(R.string.shared_tools_retry),
        onAction = { AdbConnectManager.refresh() }
    )
}

@Composable
private fun StatusCard(state: AdbConnectManager.State, cardBg: Color) {
    val connected = state.connectedDevice
    val busy = state.busy
    val (tint, title, subtitle) = when {
        state.deviceInventory == AdbDeviceInventory.Failed && !state.refreshing ->
            Triple(Amber, stringResource(R.string.adb_connect_ui_status_devices_unknown), null)
        state.deviceInventory == AdbDeviceInventory.Pending || state.deviceInventory == AdbDeviceInventory.Failed ->
            Triple(MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.adb_connect_ui_checking_devices), null)
        state.adbBroken != null -> Triple(MaterialTheme.colorScheme.error, stringResource(R.string.adb_connect_ui_status_start_failed), stringResource(R.string.adb_connect_ui_repair_in_tools))
        state.adbInstalled == false -> Triple(Amber, stringResource(R.string.adb_connect_ui_status_not_installed), stringResource(R.string.adb_connect_ui_install_in_tools))
        connected != null -> Triple(QuotaGreen, stringResource(R.string.connection_status_connected), connected.serial)
        busy != null -> Triple(MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.adb_connect_ui_status_connecting), busy)
        else -> Triple(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), stringResource(R.string.adb_connect_ui_status_disconnected),
            if (state.pairedOnce) stringResource(R.string.adb_connect_ui_enable_wireless) else stringResource(R.string.adb_connect_ui_pair_once))
    }
    com.agclio.ui.designsystem.DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(title = "ADB", subtitle = subtitle, icon = DsRoundedIcons.Device,
            trailing = {
                DsStatusPill(label = title, dotColor = tint)
            })
    }
}

@Composable
private fun PairingSteps() {
    var expanded by remember { mutableStateOf(false) }
    DsSpacedColumn(verticalSpacing = AgclioDesign.spacing.xs) {
        DsDisclosureHeader(title = stringResource(R.string.adb_connect_ui_pairing_steps), expanded = expanded, onToggle = { expanded = !expanded }, compact = true)
        DsExpandableContent(expanded = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                listOf(
                    stringResource(R.string.adb_connect_ui_pairing_step_start),
                    stringResource(R.string.adb_connect_ui_pairing_step_use_code),
                    stringResource(R.string.adb_connect_ui_pairing_step_notification),
                ).forEachIndexed { i, text -> Hint("${i + 1}. $text") }
                Hint(stringResource(R.string.adb_connect_screen_stay_in_settings_while_you_do_this))
            }
        }
    }
}

@Composable
private fun PairingStatus(pairing: Pairing) {
    when (pairing) {
        Pairing.Idle -> return
        Pairing.Searching -> DsLoadingRow(stringResource(R.string.adb_connect_ui_pairing_waiting))
        is Pairing.Ready -> DsHintBanner(text = stringResource(R.string.adb_connect_ui_pairing_ready, pairing.port), icon = DsRoundedIcons.About, tone = DsStatusTone.NEUTRAL)
        is Pairing.InProgress -> DsLoadingRow(stringResource(R.string.settings_form_adb_pairing_port, pairing.port))
        Pairing.Paired -> com.agclio.ui.designsystem.DsStatusPill(label = stringResource(R.string.adb_connect_ui_pairing_completed), tone = DsStatusTone.SUCCESS)
        is Pairing.Failed -> DsHintBanner(text = pairing.message, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
    }
}

@Composable
private fun AdbManualConnectForm(
    manualHost: String,
    serverMode: Boolean,
    busy: Boolean,
    expanded: Boolean,
    onCollapse: () -> Unit
) {
    var host by remember(manualHost) { mutableStateOf(manualHost) }
    var port by remember { mutableStateOf("") }
    var attempted by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded) attempted = false
    }
    val hostValid = serverMode || AdbConnectManager.validManualHost(host)
    val validPort = AdbConnectManager.parsePort(port)
    val submit = {
        attempted = true
        if (!busy && hostValid && validPort != null) {
            AdbConnectManager.connectManually(host, validPort)
            port = ""
            attempted = false
            onCollapse()
        }
    }
    if (!serverMode) {
        DsTextField(
            value = host,
            onValueChange = { host = it.trim() },
            label = stringResource(R.string.settings_form_adb_host),
            placeholder = "192.168.1.20",
            supportingText = stringResource(R.string.settings_form_adb_host_error).takeIf { attempted && !hostValid },
            isError = attempted && !hostValid,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth()
        )
    }
    DsFormGroup {
        DsFormFieldRow(
            label = stringResource(R.string.settings_form_adb_connect_port),
            value = port,
            onValueChange = { port = it.filter { c -> c in '0'..'9' }.take(5) },
            supportingText = stringResource(
                if (attempted && validPort == null) R.string.settings_form_adb_port_error
                else R.string.settings_form_adb_connect_port_hint
            ),
            isError = attempted && validPort == null,
            showDivider = false,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() })
        )
    }
    DsActionPair(
        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
        primaryLabel = stringResource(R.string.agy_cloud_ui_connect),
        onSecondary = onCollapse,
        onPrimary = submit,
        primaryEnabled = !busy,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ManualPairingForm(
    enabled: Boolean,
    onCollapse: () -> Unit
) {
    val context = LocalContext.current
    var port by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    val validPort = AdbConnectManager.parsePort(port)
    val canPair = enabled && validPort != null && code.length == 6
    val submit = {
        if (canPair && validPort != null) {
            AdbConnectManager.pairManually(context, validPort, code)
            port = ""
            code = ""
            onCollapse()
        }
    }
    Hint(stringResource(R.string.adb_connect_screen_use_this_on_a_split_screen_or))
    DsFormGroup {
        DsFormFieldRow(
            label = stringResource(R.string.settings_form_adb_pair_port),
            value = port,
            onValueChange = { port = it.filter { c -> c in '0'..'9' }.take(5) },
            supportingText = stringResource(R.string.settings_form_adb_port_error).takeIf { port.isNotEmpty() && validPort == null },
            isError = port.isNotEmpty() && validPort == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next)
        )
        DsFormFieldRow(
            label = stringResource(R.string.settings_form_adb_pair_code),
            value = code,
            onValueChange = { code = it.filter { c -> c in '0'..'9' }.take(6) },
            showDivider = false,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() })
        )
    }
    DsActionPair(
        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
        primaryLabel = stringResource(R.string.adb_connect_screen_pair),
        onSecondary = onCollapse,
        onPrimary = submit,
        primaryEnabled = canPair,
        modifier = Modifier.fillMaxWidth()
    )
}

