package com.agclio.ui.dsh

import com.agclio.core.resources.R
import com.agclio.data.agent.dsh.DshChatBackend
import com.agclio.data.agent.dsh.DshWebConsoleSession
import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeLibc
import com.agclio.data.local.SharedTool
import com.agclio.data.local.SharedTools
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsPasswordFormFieldRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.settings.AgentSettingAction
import com.agclio.ui.settings.AgentSettingsDetails
import com.agclio.ui.settings.AgentSettingsStatusHeader
import com.agclio.ui.settings.ComponentTransferProgress
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSheet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun DshServerPage(backend: DshChatBackend) {
    val context = LocalContext.current
    val observedRuntimeStatus by backend.runtimeStatus.collectAsStateWithLifecycle()
    val installProgress by DshLocalRuntime.installProgress.collectAsStateWithLifecycle()
    val currentRuntime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val runtimeStatus = observedRuntimeStatus.takeIf { it.runtimeId == currentRuntime.id }
        ?: DshLocalRuntime.Status(runtimeId = currentRuntime.id)
    val connected by backend.connected.collectAsStateWithLifecycle()
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val remoteBaseUrl by backend.remoteBaseUrl.collectAsStateWithLifecycle()
    val remoteHostHeader by backend.remoteHostHeader.collectAsStateWithLifecycle()
    val serviceError by backend.localEngineError.collectAsStateWithLifecycle()
    val installError = installProgress?.takeIf { it.runtimeId == currentRuntime.id && it.finished }?.error

    var showRemoteForm by remember { mutableStateOf(false) }
    var remoteUrlInput by remember(remoteBaseUrl) { mutableStateOf(remoteBaseUrl) }
    var remoteHostInput by remember(remoteHostHeader) { mutableStateOf(remoteHostHeader) }
    var headlessFastBoot by remember { mutableStateOf(DshLocalRuntime.isHeadlessFastBootEnabled(context)) }
    var disabledModules by remember { mutableStateOf(DshLocalRuntime.disabledOptionalModules(context)) }
    val consoleScope = rememberCoroutineScope()
    var webConsoleSession by remember(backend, remoteBaseUrl, remoteHostHeader) {
        mutableStateOf<DshWebConsoleSession?>(null)
    }
    var confirmDisableHeadlessForWeb by remember(backend, remoteBaseUrl, remoteHostHeader) {
        mutableStateOf<DshWebConsoleSession?>(null)
    }
    var pendingOpenWebConsole by remember { mutableStateOf(false) }
    val consoleReady = if (remoteBaseUrl.isBlank() && backend.usesNativeChat() &&
        !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) runtimeStatus.isRunning else connected
    var consoleUnavailable by remember(consoleReady, remoteBaseUrl, remoteHostHeader) { mutableStateOf(false) }

     LaunchedEffect(consoleReady, runtimeStatus, webConsoleSession) {
        val current = webConsoleSession ?: return@LaunchedEffect
        if (consoleReady && current.isCurrent()) current.awaitReplacement()
        if (webConsoleSession === current) webConsoleSession = null
    }

    val sharedToolStates by SharedTools.states.collectAsStateWithLifecycle()
    val nodeToolState = sharedToolStates[SharedTool.NODE]
    val localRuntimeReady = !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
        remoteBaseUrl.isBlank() && currentRuntime.isInstalled && currentRuntime.supportsStdio
    val environmentStates by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val executors by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val phase = RuntimeEnvironments.independentDistro(currentRuntime)?.let { environmentStates[it]?.phase }
    LaunchedEffect(backend, currentRuntime.identity, phase, executors) {
        backend.probeLocalEngine()
    }
    val hasNodeNpm by produceState<Boolean?>(
        null, currentRuntime.identity, phase, executors, localRuntimeReady, nodeToolState?.inventoryRevision,
    ) {
        value = null
        if (localRuntimeReady) {
            val found = SharedTools.inspectSelectedExecutables(context, currentRuntime, listOf("node", "npm"))
            value = found?.let { "node" in it && "npm" in it }
        }
    }
    val nodeBusy = remoteBaseUrl.isBlank() && nodeToolState?.running == true
    val canInstallPortableNode = SharedTools.supported(context) &&
        RuntimeEnvironments.independentDistro(currentRuntime)?.libc == RuntimeLibc.GLIBC
    val canInstallNativeNode = SharedTools.canInstallNative(currentRuntime, SharedTool.NODE)
    val showInstallNodePrereq = localRuntimeReady && hasNodeNpm == false && (canInstallPortableNode || canInstallNativeNode)

    val rustPreflight by com.agclio.data.session.RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val rustDshBinaryInstalled = rustPreflight?.takeIf {
        it.runtimeId == null || it.runtimeId == currentRuntime.id
    }?.providers?.firstOrNull { it.provider.equals("dsh", ignoreCase = true) }?.binaryInstalled
    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
    val starting = runtimeStatus.phase == DshLocalRuntime.Phase.STARTING
    val dshInstalled = rustDshBinaryInstalled ?: runtimeStatus.installed
    val dshMissing = (rustDshBinaryInstalled == false && !installing) ||
        (rustDshBinaryInstalled == null && runtimeStatus.missingExecutable)
    val busy = installing || starting || pendingOpenWebConsole
    val canManageDsh = localRuntimeReady && SharedTools.supported(context)
    val dshVersion = if (dshInstalled && localRuntimeReady && !installing) rememberDshInstalledVersion(runtimeStatus) else null
    val dshCliAction = com.agclio.ui.settings.cliComponentAction(canManageDsh,
        dshInstalled, dshMissing || installing)

    DsSettingsSubPage {
        // 1. Local Engine Status Card
        SettingsContentCard {
            AgentSettingsStatusHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agent_secondary_dsh_engine),
                status = when (runtimeStatus.phase) {
                    DshLocalRuntime.Phase.RUNNING -> stringResource(
                        if (connected) R.string.agent_secondary_dsh_connected else R.string.agent_secondary_dsh_waiting_connection
                    )
                    DshLocalRuntime.Phase.INSTALLING -> stringResource(R.string.component_transfer_dsh)
                    DshLocalRuntime.Phase.STARTING -> stringResource(R.string.agent_secondary_dsh_starting)
                    DshLocalRuntime.Phase.ERROR -> stringResource(R.string.agent_secondary_dsh_error)
                    DshLocalRuntime.Phase.STOPPED -> stringResource(
                        when {
                            dshInstalled -> R.string.agent_secondary_dsh_stopped
                            dshMissing -> R.string.agent_secondary_not_installed
                            else -> R.string.agclio_settings_not_connected
                        }
                    )
                },
                statusColor = when (runtimeStatus.phase) {
                    DshLocalRuntime.Phase.RUNNING -> if (connected) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
                    DshLocalRuntime.Phase.ERROR -> AppColors.danger
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            DshEngineWorkStatus(runtimeStatus, busy = busy,
                showLocalVersion = localRuntimeReady, installedVersion = dshVersion)

            val err = installError ?: runtimeStatus.error ?: serviceError
            if (!err.isNullOrBlank() && !busy) {
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_service), err)
            }
        }

        val consoleSupported = remember { dshConsoleProfileSupported() }
        val canOpenWebConsole = !busy && consoleReady && consoleSupported
        DsSettingsGroup(count = 1) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_dsh_ui_open_web),
                subtitle = when {
                    pendingOpenWebConsole -> stringResource(R.string.agclio_dsh_ui_web_console_restarting)
                    !consoleReady -> stringResource(R.string.agclio_settings_not_connected)
                    !consoleSupported || consoleUnavailable -> stringResource(R.string.agclio_dsh_ui_web_console_unavailable)
                    remoteBaseUrl.isBlank() && headlessFastBoot -> stringResource(R.string.agclio_dsh_ui_web_console_headless_hint)
                    else -> stringResource(R.string.agclio_dsh_ui_web_console_private)
                },
                icon = DsRoundedIcons.External,
                enabled = canOpenWebConsole,
                showChevron = true,
                onClick = {
                    val session = backend.webConsoleSession()
                    consoleUnavailable = session == null
                    if (session == null) return@DsSettingsRow
                    if (!session.isRemote && headlessFastBoot) {
                        confirmDisableHeadlessForWeb = session
                    } else {
                        webConsoleSession = session
                    }
                }
            )
        }
        confirmDisableHeadlessForWeb?.let { previous ->
            DsConfirmDialog(
                title = stringResource(R.string.agclio_dsh_ui_web_console_headless_title),
                message = stringResource(R.string.agclio_dsh_ui_web_console_headless_message),
                confirmLabel = stringResource(R.string.agclio_dsh_ui_web_console_headless_confirm),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onDismiss = { confirmDisableHeadlessForWeb = null },
                onConfirm = {
                    confirmDisableHeadlessForWeb = null
                    if (previous.isCurrent() && !previous.isRemote && !pendingOpenWebConsole) {
                        headlessFastBoot = false
                        DshLocalRuntime.setHeadlessFastBootEnabled(context, false)
                        pendingOpenWebConsole = true
                        consoleScope.launch {
                            try {
                                val fresh = backend.restartForConsole(previous)
                                val stillHeadless = fresh == null || DshLocalRuntime.isHeadlessFastBootEnabled(context)
                                consoleUnavailable = fresh == null
                                if (!stillHeadless && fresh?.isCurrent() == true) webConsoleSession = fresh
                            } finally {
                                pendingOpenWebConsole = false
                            }
                        }
                    }
                }
            )
        }
        webConsoleSession?.let { activeSession ->
            DshWebConsoleDialog(
                session = activeSession,
                onDismiss = { webConsoleSession = null }
            )
        }

        if (dshCliAction != com.agclio.ui.settings.CliComponentAction.NONE || showInstallNodePrereq) Column(
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            DsSectionHeader(stringResource(R.string.agent_secondary_service_actions))
            if (showInstallNodePrereq && !nodeBusy) {
                DsHintBanner(
                    text = stringResource(com.agclio.core.platform.R.string.dsh_install_npm_required),
                    tone = DsStatusTone.WARNING,
                )
            }
            DsGroupedCard {
                if (showInstallNodePrereq) {
                    val nodeName = "Node.js"
                    Column(Modifier.fillMaxWidth()) {
                        DsSettingsRow(
                            title = if (nodeBusy) nodeName else stringResource(R.string.agclio_acp_overview_install_node),
                            subtitle = stringResource(R.string.agclio_acp_overview_node_detail).takeUnless { nodeBusy },
                            icon = DsRoundedIcons.Download,
                            enabled = !nodeBusy,
                            showChevron = !nodeBusy,
                            onClick = {
                                if (canInstallPortableNode) SharedTools.install(context, SharedTool.NODE)
                                else SharedTools.installNative(context, SharedTool.NODE, runtime = currentRuntime)
                            },
                        )
                        if (nodeBusy) {
                            androidx.compose.foundation.layout.Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = AgclioDesign.spacing.lg)
                                    .padding(bottom = AgclioDesign.spacing.md)
                            ) {
                                ComponentTransferProgress(
                                    label = stringResource(R.string.component_transfer_installing_named, nodeName),
                                    downloaded = nodeToolState?.downloadedBytes,
                                    total = nodeToolState?.totalBytes,
                                    processingLabel = if (nodeToolState?.extracting == true) stringResource(R.string.component_transfer_unpacking) else null,
                                )
                            }
                        }
                    }
                    if (dshCliAction != com.agclio.ui.settings.CliComponentAction.NONE)
                        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                }
                when (dshCliAction) {
                    com.agclio.ui.settings.CliComponentAction.UPDATE -> com.agclio.ui.settings.AgentCliUpdateAction(
                        "dsh", currentRuntime, dshVersion,
                        enabled = !busy && !nodeBusy, busy = installing,
                        revision = installProgress?.takeIf { it.finished && it.runtimeId == currentRuntime.id },
                        // DSH reports its real download/import stage in the existing status card.
                        showTransferProgress = false,
                        onUpdate = { backend.installLocalEngine() },
                    )
                    com.agclio.ui.settings.CliComponentAction.INSTALL -> AgentSettingAction(
                        title = stringResource(R.string.agclio_dsh_native_install_engine),
                        icon = DsRoundedIcons.Download,
                        enabled = !busy && !nodeBusy && !showInstallNodePrereq,
                        busy = installing,
                        onClick = { backend.installLocalEngine() }
                    )
                    com.agclio.ui.settings.CliComponentAction.NONE -> Unit
                }
            }
        }

        val metaLines = buildList {
            if (com.agclio.data.preferences.AppBuildConfig.isDebug) {
                runtimeStatus.runtimeId?.let { add(stringResource(R.string.agclio_dsh_native_environment, it)) }
                runtimeStatus.binaryPath?.let { add(stringResource(R.string.agclio_dsh_native_binary, it)) }
                runtimeStatus.baseUrl?.let { add(stringResource(R.string.agclio_dsh_native_loopback, it)) }
            }
            if (models.isNotEmpty()) add(pluralStringResource(R.plurals.agclio_dsh_native_available_models, models.size, models.size))
        }
        if (metaLines.isNotEmpty()) {
            AgentSettingsDetails(stringResource(R.string.agclio_agent_cli_details), DsRoundedIcons.Terminal) {
                SelectionContainer {
                    Text(metaLines.joinToString("\n"), style = AgclioDesign.typography.codeInline)
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(R.string.agent_secondary_advanced))
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agent_secondary_dsh_fast_boot),
                    subtitle = stringResource(R.string.agent_secondary_dsh_fast_boot_detail),
                    trailing = {
                        DsSwitch(
                            checked = headlessFastBoot,
                            onCheckedChange = { enabled ->
                                headlessFastBoot = enabled
                                DshLocalRuntime.setHeadlessFastBootEnabled(context, enabled)
                                if (remoteBaseUrl.isBlank() && (runtimeStatus.isRunning || connected)) {
                                    backend.restartLocalEngine()
                                }
                            }
                        )
                    }
                )
            }
        }
        AgentSettingsDetails(
            title = stringResource(R.string.agent_secondary_dsh_modules),
            subtitle = if (disabledModules.isEmpty()) stringResource(R.string.agent_secondary_dsh_modules_all)
                else stringResource(R.string.agent_secondary_dsh_modules_disabled, disabledModules.size),
            icon = DsRoundedIcons.Extensions
        ) {
            val modules = DshLocalRuntime.OptionalModule.entries
            DsSettingsGroup(modules.size) { index ->
                val module = modules[index]
                DsSettingsRow(
                    title = module.label,
                    subtitle = module.description,
                    trailing = {
                        DsSwitch(
                            checked = module !in disabledModules,
                            onCheckedChange = { enabled ->
                                DshLocalRuntime.setOptionalModuleDisabled(context, module, disabled = !enabled)
                                disabledModules = DshLocalRuntime.disabledOptionalModules(context)
                                if (remoteBaseUrl.isBlank() && (runtimeStatus.isRunning || connected)) {
                                    backend.restartLocalEngine()
                                }
                            }
                        )
                    }
                )
            }
        }

        DsSettingsGroup(if (remoteBaseUrl.isNotBlank()) 2 else 1, dividerStartIndent = 54.dp) { index ->
            if (index == 0) DsSettingsRow(
                title = stringResource(R.string.settings_form_dsh_remote),
                subtitle = stringResource(
                    if (remoteBaseUrl.isNotBlank()) R.string.settings_form_dsh_remote_configured else R.string.settings_form_dsh_remote_optional
                ),
                icon = DsRoundedIcons.Network,
                showChevron = true,
                onClick = {
                    remoteUrlInput = remoteBaseUrl
                    remoteHostInput = remoteHostHeader
                    showRemoteForm = true
                }
            ) else DsSettingsRow(
                title = stringResource(R.string.settings_form_dsh_use_local),
                icon = DsRoundedIcons.Refresh,
                onClick = {
                    remoteUrlInput = ""
                    remoteHostInput = ""
                    backend.disconnectRemoteAndUseLocal()
                }
            )
        }
        if (showRemoteForm) SettingsSheet(
            title = stringResource(R.string.settings_form_dsh_remote),
            onDismiss = { showRemoteForm = false },
            onConfirm = {
                backend.connectRemote(
                    baseUrlOrLaunchUrl = remoteUrlInput.trim(),
                    hostHeader = remoteHostInput.trim().takeIf { it.isNotEmpty() }
                )
                showRemoteForm = false
            },
            confirmEnabled = remoteUrlInput.isNotBlank(),
            confirmContentDescription = stringResource(R.string.agy_cloud_ui_connect),
        ) {
            DsFormGroup {
                DsPasswordFormFieldRow(
                    label = stringResource(R.string.settings_form_dsh_url),
                    value = remoteUrlInput,
                    onValueChange = { remoteUrlInput = it },
                    showDescription = stringResource(R.string.settings_form_show_address),
                    hideDescription = stringResource(R.string.settings_form_hide_address),
                    supportingText = stringResource(R.string.settings_form_dsh_url_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)
                )
                DsFormFieldRow(
                    label = stringResource(R.string.settings_form_dsh_host_optional),
                    value = remoteHostInput,
                    onValueChange = { remoteHostInput = it },
                    supportingText = stringResource(R.string.settings_form_dsh_host_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    showDivider = false
                )
            }
        }

        // 4. Recent Logs (collapsed by default to keep the settings page scannable)
        if (runtimeStatus.recentLogs.isNotEmpty()) {
            AgentSettingsDetails(
                title = stringResource(R.string.cli_panel_service_detail),
                icon = DsRoundedIcons.Terminal
            ) {
                SelectionContainer {
                    Text(
                        runtimeStatus.recentLogs.takeLast(24).joinToString("\n"),
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
