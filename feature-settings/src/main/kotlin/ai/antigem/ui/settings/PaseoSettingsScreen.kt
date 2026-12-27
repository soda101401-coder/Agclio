package ai.antigem.ui.settings

import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.core.resources.R
import ai.antigem.data.agent.paseo.PaseoV2Controller
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoHostInput
import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.data.local.LocalCliSandboxAgent
import ai.antigem.data.local.LocalCliSandboxPrefs
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class PaseoSettingsPage(val labelRes: Int) {
    CONNECTION(R.string.agclio_paseo_connection), MODELS(R.string.agclio_paseo_defaults)
}

@Composable
fun PaseoSettingsScreen(backend: PaseoV2Controller, onOpenAgents: () -> Unit) {
    val saved by backend.connectionConfig.collectAsStateWithLifecycle()
    val diagnostic by backend.diagnostic.collectAsStateWithLifecycle()
    val connectionTest by backend.connectionTest.collectAsStateWithLifecycle()
    val connected by backend.connected.collectAsStateWithLifecycle()
    val startupPhase by backend.startupPhase.collectAsStateWithLifecycle()
    val startupError by backend.startupError.collectAsStateWithLifecycle()
    val toolsInjected by backend.toolsInjected.collectAsStateWithLifecycle()
    val error by backend.error.collectAsStateWithLifecycle()
    val hosts by backend.hosts.collectAsStateWithLifecycle()
    val selection = saved.selection
    val providers by backend.providers.collectAsStateWithLifecycle()
    val profiles by backend.profiles.collectAsStateWithLifecycle()
    val workspaces by backend.workspaces.collectAsStateWithLifecycle()
    val startupLabel = when (startupPhase) {
        PaseoStartupPhase.IDLE -> stringResource(R.string.agclio_paseo_idle)
        PaseoStartupPhase.STARTING -> stringResource(R.string.agclio_paseo_starting)
        PaseoStartupPhase.CONNECTING -> stringResource(R.string.agclio_paseo_connecting)
        PaseoStartupPhase.INITIALIZING -> stringResource(R.string.agclio_paseo_initializing)
        PaseoStartupPhase.READY -> when {
            providers.none { it.available } -> stringResource(R.string.agclio_paseo_no_provider)
            toolsInjected == false -> stringResource(R.string.agclio_paseo_tools_disabled)
            toolsInjected == null -> stringResource(R.string.agclio_paseo_tools_unknown)
            else -> stringResource(R.string.agclio_paseo_ready)
        }
        PaseoStartupPhase.FAILED -> stringResource(R.string.agclio_paseo_startup_failed)
    }

    var mode by remember(saved) { mutableStateOf(saved.mode) }
    var endpoint by remember(saved) { mutableStateOf(saved.endpoint) }
    var auth by remember(saved) { mutableStateOf(saved.authMode) }
    var dataDirectory by remember(saved) { mutableStateOf(saved.dataDirectory) }
    var password by remember { mutableStateOf("") }
    var showLocalEditor by remember { mutableStateOf(false) }
    var localSaveError by remember { mutableStateOf<String?>(null) }

    var showHostDialog by remember { mutableStateOf(false) }
    var editingHostId by remember { mutableStateOf<String?>(null) }
    var hostLabel by remember { mutableStateOf("") }
    var hostConnection by remember { mutableStateOf("") }
    var hostFormError by remember { mutableStateOf<String?>(null) }
    var hostToDelete by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showGuide by remember { mutableStateOf(false) }

    var provider by remember(selection.provider) { mutableStateOf(selection.provider.orEmpty()) }
    var model by remember(selection.model) { mutableStateOf(selection.model.orEmpty()) }
    var profile by remember(selection.profileId, profiles) {
        mutableStateOf(profiles.firstOrNull { it.id == selection.profileId })
    }
    val selectedProviderId = provider.ifBlank { profile?.provider.orEmpty() }
        .ifBlank { providers.firstOrNull { it.available }?.id.orEmpty() }
    val selectedProvider = providers.firstOrNull { it.id == selectedProviderId }

    var page by rememberSaveable { mutableStateOf<PaseoSettingsPage?>(null) }
    LaunchedEffect(saved.enabled) { if (!saved.enabled) page = null }
    var showDiagnostics by remember { mutableStateOf(false) }
    val connectionUnavailable = !connected && (startupPhase == PaseoStartupPhase.IDLE || startupPhase == PaseoStartupPhase.FAILED || startupPhase == PaseoStartupPhase.READY)
    val paseoScreenContext = androidx.compose.ui.platform.LocalContext.current
    val unifiedStatusSubtitle = if (!saved.enabled) {
        stringResource(R.string.agclio_paseo_ui_enable_hint)
    } else {
        listOfNotNull(
            startupLabel,
            saved.endpoint.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
    }

    SettingsPageBody {
        // Unified single status & enable header card (1 Paseo logo, 1 status line, 1 switch)
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = "Paseo",
                subtitle = unifiedStatusSubtitle,
                leading = {
                    ai.antigem.ui.components.BrandLogo(
                        spec = ai.antigem.ui.components.BrandMarks.PASEO,
                        size = ai.antigem.ui.components.BrandLogoSizes.Settings
                    )
                },
                onClick = if (!saved.enabled) onOpenAgents else null,
                showChevron = !saved.enabled
            )
        }
        if (!saved.enabled) {
            SettingsSectionFooter(stringResource(R.string.agclio_paseo_ui_disabled))
        } else {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(stringResource(R.string.settings_group_service))
        val showReconnectRow = !connected || connectionUnavailable
        val serviceRowCount = if (showReconnectRow) 2 else 1
        val consoleUrl = backend.consoleWebUrl()
        DsSettingsGroup(serviceRowCount, dividerStartIndent = 54.dp) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_paseo_ui_open_web),
                    subtitle = consoleUrl.takeIf { connected },
                    icon = DsRoundedIcons.External,
                    enabled = connected,
                    showChevron = true,
                    onClick = { openAgentSignInBrowser(paseoScreenContext, consoleUrl) }
                )
                else -> DsSettingsRow(
                    title = stringResource(if (connectionUnavailable) R.string.agclio_connection_retry else R.string.agclio_paseo_reconnect),
                    icon = DsRoundedIcons.Refresh,
                    onClick = backend::reconnect
                )
            }
        }
        }
        (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        }

        SettingsSectionFooter(stringResource(R.string.chat_cli_wakes_on_send))
        val paseoContext = androidx.compose.ui.platform.LocalContext.current
        val paseoSandboxEnabled by remember(paseoContext) {
            ai.antigem.data.local.LocalCliSandboxPrefs.observeEnabled(
                paseoContext,
                ai.antigem.data.local.LocalCliSandboxAgent.PASEO
            )
        }.collectAsStateWithLifecycle()
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_paseo_ui_sandbox),
                subtitle = stringResource(R.string.agclio_paseo_ui_sandbox_hint),
                onClick = {
                    ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                        paseoContext,
                        ai.antigem.data.local.LocalCliSandboxAgent.PASEO,
                        !paseoSandboxEnabled
                    )
                },
                trailing = {
                    DsSwitch(
                        checked = paseoSandboxEnabled,
                        onCheckedChange = { enabled ->
                            ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                                paseoContext,
                                ai.antigem.data.local.LocalCliSandboxAgent.PASEO,
                                enabled
                            )
                        }
                    )
                }
            )
        }
        key(saved.mode, saved.endpoint, saved.dataDirectory) {
            PaseoToolsSetting(backend, connected)
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(stringResource(R.string.settings_group_configuration))
        DsGroupedCard {
            DsSettingsRow(
                title = stringResource(PaseoSettingsPage.MODELS.labelRes),
                subtitle = selectedProviderId.takeIf { it.isNotBlank() }?.let { p ->
                    val m = model.ifBlank { profile?.model.orEmpty() }
                    if (m.isNotBlank()) "$p · $m" else p
                },
                icon = DsRoundedIcons.Model,
                showChevron = true,
                onClick = { page = PaseoSettingsPage.MODELS }
            )
            DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
            DsSettingsRow(
                title = stringResource(R.string.agclio_paseo_ui_hosts),
                subtitle = if (hosts.isEmpty()) null else pluralStringResource(R.plurals.agclio_paseo_ui_host_count, hosts.size, hosts.size),
                icon = DsRoundedIcons.Link,
                showChevron = true,
                onClick = { page = PaseoSettingsPage.CONNECTION }
            )
            if (AppBuildConfig.isDebug) {
                DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                DsSettingsRow(
                    title = stringResource(R.string.agclio_paseo_diagnostics),
                    icon = DsRoundedIcons.About,
                    showChevron = true,
                    onClick = { showDiagnostics = true }
                )
            }
        }
        }
        FeatureGuideRow(title = stringResource(R.string.agclio_paseo_guide), subtitle = stringResource(R.string.agclio_paseo_guide_subtitle), onClick = { showGuide = true })
        }
    }

    if (showDiagnostics) {
        SettingsSheet(
            title = stringResource(R.string.agclio_paseo_diagnostics),
            onDismiss = { showDiagnostics = false }
        ) {
            val snapshot = diagnostic
            if (snapshot == null) {
                SettingsSectionFooter(stringResource(R.string.agclio_paseo_no_diagnostics))
            } else {
                SettingsSectionFooter(stringResource(
                    R.string.agclio_paseo_diag_address,
                    stringResource(if (snapshot.mode == PaseoConnectionMode.AUTO) R.string.agclio_paseo_auto else R.string.agclio_paseo_manual),
                    snapshot.endpoint.orEmpty()
                ))
                SettingsSectionFooter(stringResource(
                    R.string.agclio_paseo_diag_connection,
                    stringResource(if (snapshot.daemonOnline == true) R.string.agclio_paseo_online else R.string.agclio_paseo_offline),
                    stringResource(if (snapshot.handshakeSuccessful == true) R.string.agclio_paseo_success else R.string.agclio_paseo_not_success),
                    stringResource(if (snapshot.authenticationSuccessful == true) R.string.agclio_paseo_success else R.string.agclio_paseo_unconfirmed)
                ))
                SettingsSectionFooter(stringResource(
                    R.string.agclio_paseo_diag_counts,
                    snapshot.workspaceCount ?: 0,
                    snapshot.agentCount ?: 0,
                    snapshot.providerCount ?: 0
                ))
                snapshot.serverVersion?.let { ver ->
                    SettingsSectionFooter(stringResource(R.string.agclio_paseo_diag_version, ver, snapshot.protocolVersion?.toString() ?: "?"))
                }
                snapshot.error?.let {
                    DsHintBanner(text = stringResource(R.string.agclio_paseo_diag_error, it), icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
                }
            }
        }
    }

    page?.let { currentPage ->
        SettingsSubPage(
            title = stringResource(currentPage.labelRes),
            onBack = { showHostDialog = false; page = null },
            actions = if (currentPage == PaseoSettingsPage.CONNECTION) {
                {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Add,
                        onClick = {
                            editingHostId = null
                            hostLabel = ""
                            hostConnection = ""
                            hostFormError = null
                            showHostDialog = true
                        },
                        contentDescription = stringResource(R.string.agclio_paseo_add_host)
                    )
                }
            } else null
        ) {
            if (currentPage == PaseoSettingsPage.CONNECTION) {
                LaunchedEffect(backend) { backend.refreshHosts() }
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_daemon_connection))
                DsGroupedCard {
                    DsSettingsRow(title = stringResource(R.string.agclio_paseo_edit_connection),
                        subtitle = if (saved.mode == PaseoConnectionMode.AUTO) stringResource(R.string.agclio_paseo_auto_discovery) else saved.endpoint,
                        icon = DsRoundedIcons.Edit, showChevron = true, onClick = {
                        mode = saved.mode
                        endpoint = saved.endpoint
                        auth = saved.authMode
                        dataDirectory = saved.dataDirectory
                        password = ""
                        localSaveError = null
                        showLocalEditor = true
                    })
                    if (saved.mode == PaseoConnectionMode.MANUAL && !connected) {
                        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        DsSettingsRow(title = stringResource(R.string.agclio_paseo_test_connection), icon = DsRoundedIcons.About, enabled = connectionTest?.success != null || connectionTest == null, onClick = backend::testConnection)
                    }
                }
                }
                connectionTest?.let { result ->
                    when (result.success) {
                        null -> DsLoadingRow(label = result.message)
                        true -> DsHintBanner(text = result.message, tone = DsStatusTone.SUCCESS)
                        false -> DsHintBanner(text = result.message, tone = DsStatusTone.DANGER)
                    }
                }

                DsSectionHeader(stringResource(R.string.agclio_paseo_remote_hosts))
                if (hosts.isEmpty()) {
                    DsEmptyState(icon = DsRoundedIcons.Hub, title = stringResource(R.string.agclio_paseo_no_hosts))
                } else {
                    var hostMenuId by remember { mutableStateOf<String?>(null) }
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        hosts.forEach { host ->
                            val isSelected = selection.hostId == host.registrationId
                            SettingsContentCard {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = host.label ?: host.targetDescription,
                                            style = AgclioDesign.typography.rowTitle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = listOfNotNull(
                                                host.targetDescription.takeIf { it != host.label },
                                                host.status
                                            ).joinToString(" · "),
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (isSelected) {
                                        DsStatusPill(label = stringResource(R.string.agclio_paseo_current_host), tone = DsStatusTone.SUCCESS)
                                    }
                                    Box {
                                        DsIconButton(
                                            icon = DsRoundedIcons.More,
                                            label = host.label ?: host.targetDescription,
                                            onClick = { hostMenuId = host.registrationId },
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        DsAnchoredPopup(
                                            expanded = hostMenuId == host.registrationId,
                                            onDismissRequest = { if (hostMenuId == host.registrationId) hostMenuId = null },
                                            fitContent = true
                                        ) {
                                            if (!isSelected) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.agclio_paseo_switch_host)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Check, null) },
                                                    onClick = {
                                                        hostMenuId = null
                                                        backend.selectHost(host.registrationId)
                                                        backend.refreshHosts()
                                                    }
                                                )
                                                DsHairlineDivider()
                                            }
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.agclio_paseo_edit)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                                onClick = {
                                                    hostMenuId = null
                                                    editingHostId = host.registrationId
                                                    hostLabel = host.label.orEmpty()
                                                    hostConnection = host.targetDescription
                                                    hostFormError = null
                                                    showHostDialog = true
                                                }
                                            )
                                            DsHairlineDivider()
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.browser_screen_delete), color = AppColors.danger) },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                onClick = {
                                                    hostMenuId = null
                                                    hostToDelete = host.registrationId to (host.label ?: host.targetDescription)
                                                }
                                            )
                                        }
                                    }
                                }
                                host.error?.let {
                                    DsHintBanner(text = it, tone = DsStatusTone.DANGER, modifier = Modifier.padding(top = AgclioDesign.spacing.sm))
                                }
                            }
                        }
                    }
                }
            }

            if (currentPage == PaseoSettingsPage.MODELS) {
                if (!connected || providers.none { it.available }) {
                    ai.antigem.ui.designsystem.DsEmptyState(
                        icon = DsRoundedIcons.Disconnected,
                        title = if (!connected) stringResource(R.string.agclio_paseo_ui_models_disconnected)
                        else stringResource(R.string.agclio_paseo_ui_models_empty),
                        kind = ai.antigem.ui.designsystem.DsEmptyStateKind.INLINE
                    )
                    DsButton(
                        text = if (!connected) stringResource(R.string.agclio_paseo_ui_connect) else stringResource(R.string.agclio_paseo_ui_refresh_models),
                        kind = if (!connected) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { if (!connected) backend.reconnect() else backend.refresh() },
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_new_agent_defaults))
                DsGroupedCard {
                    PaseoChoice("Provider", providers.filter { it.available }.map { it.id }, selectedProviderId) { value ->
                        provider = value
                        model = ""
                        profile = null
                        backend.setDefaultPaseoSelection(provider, null, null)
                    }
                    DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    PaseoChoice(stringResource(R.string.agclio_paseo_model), selectedProvider?.models.orEmpty().filter { it.isSelectable }.map { it.id }, model.ifBlank { profile?.model.orEmpty() }) { value ->
                        model = value
                        profile = null
                        backend.setDefaultPaseoSelection(selectedProviderId, model, null)
                    }
                    DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    val availableProfiles = profiles.filter { candidate ->
                        providers.any { it.id == candidate.provider && it.available }
                    }.distinctBy { it.id }
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.agent_control_profile),
                        options = availableProfiles.map { DsSegmentOption(value = it.id, label = it.name) },
                        selected = profile?.id.orEmpty(),
                        onSelect = { id ->
                            availableProfiles.firstOrNull { it.id == id }?.let { chosen ->
                                val previousModel = model.takeIf { selectedProviderId == chosen.provider }
                                val chosenModel = chosen.model?.takeIf(String::isNotBlank) ?: previousModel
                                profile = chosen
                                provider = chosen.provider
                                model = chosenModel.orEmpty()
                                backend.setDefaultPaseoSelection(chosen.provider, chosenModel, chosen.id)
                            }
                        }
                    )
                }
                }
            }
        }
    }

    if (showLocalEditor) {
        val invalidEndpointMessage = stringResource(R.string.agclio_paseo_invalid_endpoint)
        PaseoLocalConnectionEditor(
            mode = mode,
            endpoint = endpoint,
            auth = auth,
            dataDirectory = dataDirectory,
            password = password,
            localSaveError = localSaveError,
            onModeChange = { mode = it },
            onEndpointChange = { endpoint = it; localSaveError = null },
            onAuthChange = { auth = it },
            onDataDirectoryChange = { dataDirectory = it },
            onPasswordChange = { password = it },
            onBack = { showLocalEditor = false },
            onSave = {
                localSaveError = if (mode == PaseoConnectionMode.MANUAL && !isValidWsEndpoint(endpoint)) {
                    invalidEndpointMessage
                } else null
                if (localSaveError == null) {
                    backend.saveConnectionConfig(saved.copy(mode=mode,endpoint=endpoint.trim(),authMode=auth,dataDirectory=dataDirectory.trim(),password=password.takeIf(String::isNotBlank))) { result ->
                        result.onSuccess{password="";showLocalEditor=false}.onFailure{localSaveError=it.message}
                    }
                }
            },
        )
    }

    if (showHostDialog && page == PaseoSettingsPage.CONNECTION) {
        val missingAddressMessage = stringResource(R.string.agclio_paseo_missing_address)
        SettingsSheet(
            title = stringResource(if (editingHostId == null) R.string.agclio_paseo_add_host_title else R.string.agclio_paseo_edit_host_title),
            onDismiss = { showHostDialog = false },
            leading = {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.accounts_ui_cancel),
                    onClick = { showHostDialog = false }
                )
            },
            headerActions = {
                DsIconButton(
                    icon = DsRoundedIcons.Check,
                    label = stringResource(R.string.claude_providers_page_save),
                    enabled = hostConnection.isNotBlank(),
                    onClick = {
                        val conn = hostConnection.trim()
                        if (conn.isBlank()) {
                            hostFormError = missingAddressMessage
                        } else {
                            val targetId = editingHostId
                            if (targetId == null) {
                                backend.addHost(PaseoHostInput(connection = conn, label = hostLabel.trim().ifBlank { null }))
                            } else {
                                backend.updateHost(targetId, label = hostLabel.trim().ifBlank { null }, connection = conn)
                            }
                            showHostDialog = false
                        }
                    }
                )
            }
        ) {
            DsFormFieldRow(
                value = hostLabel,
                onValueChange = { hostLabel = it },
                label = stringResource(R.string.agclio_paseo_host_name),
                placeholder = stringResource(R.string.agclio_paseo_ui_host_name_example)
            )
            DsFormFieldRow(
                value = hostConnection,
                onValueChange = { hostConnection = it; hostFormError = null },
                label = stringResource(R.string.agclio_paseo_host_address),
                isError = hostFormError != null,
                supportingText = hostFormError,
                placeholder = stringResource(R.string.agclio_paseo_ui_host_address_example),
                required = true,
                showDivider = false
            )
        }
    }

    hostToDelete?.let { (id, label) ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_paseo_delete_host),
            message = stringResource(R.string.agclio_paseo_remove_host_message, label),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                backend.removeHost(id)
                hostToDelete = null
            },
            onDismiss = { hostToDelete = null }
        )
    }

    if (showGuide) {
        PaseoGuideDialog(onDismiss = { showGuide = false })
    }
}
