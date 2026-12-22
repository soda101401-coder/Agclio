package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoHostInput
import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.data.agent.paseo.PaseoStartupPolicy
import ai.antigem.data.local.LocalCliSandboxAgent
import ai.antigem.data.local.LocalCliSandboxPrefs
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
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
import androidx.compose.runtime.collectAsState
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
fun PaseoSettingsScreen(backend: PaseoChatBackend) {
    val saved by backend.connectionConfig.collectAsState()
    val localService by backend.localService.collectAsState()
    var showVersions by remember { mutableStateOf(false) }
    LaunchedEffect(backend, localService.runtimeId) { backend.refreshLocalService() }
    val diagnostic by backend.diagnostic.collectAsState()
    val connectionTest by backend.connectionTest.collectAsState()
    val connected by backend.connected.collectAsState()
    val startupPhase by backend.startupPhase.collectAsState()
    val startupError by backend.startupError.collectAsState()
    val toolsInjected by backend.toolsInjected.collectAsState()
    val error by backend.error.collectAsState()
    val hosts by backend.hosts.collectAsState()
    val selection = saved.selection
    val providers by backend.providers.collectAsState()
    val profiles by backend.profiles.collectAsState()
    val workspaces by backend.workspaces.collectAsState()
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
    var addHostExpanded by remember { mutableStateOf(false) }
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
    val defaultWorkspace = workspaces.firstOrNull { it.id == selection.workspaceId }
    val defaultCwd = defaultWorkspace?.let { it.workspaceDirectory.ifBlank { it.projectRootPath } }?.takeIf(String::isNotBlank)

    var page by rememberSaveable { mutableStateOf<PaseoSettingsPage?>(null) }
    LaunchedEffect(saved.enabled) { if (!saved.enabled) page = null }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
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
                onClick = { backend.setEnabled(!saved.enabled) },
                trailing = {
                    DsSwitch(
                        checked = saved.enabled,
                        onCheckedChange = backend::setEnabled,
                    )
                }
            )
        }
        if (!saved.enabled) {
            SettingsSectionFooter(stringResource(R.string.agclio_paseo_ui_disabled))
        } else {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(stringResource(R.string.settings_group_service))
        val showLocalServiceRow = saved.mode == PaseoConnectionMode.AUTO
        val serviceRowCount = if (showLocalServiceRow) 3 else 2
        val consoleUrl = backend.consoleWebUrl()
        DsSettingsGroup(serviceRowCount) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_paseo_ui_open_web),
                    subtitle = consoleUrl.takeIf { connected },
                    icon = DsRoundedIcons.External,
                    enabled = connected,
                    showChevron = true,
                    onClick = { openAgentSignInBrowser(paseoScreenContext, consoleUrl) }
                )
                1 -> if (showLocalServiceRow) {
                    val version = localService.version
                    Column(Modifier.fillMaxWidth()) {
                        Box {
                            DsSettingsRow(
                                title = stringResource(when {
                                    localService.installing -> R.string.paseo_local_service_installing
                                    version != null -> R.string.paseo_local_service_installed
                                    else -> R.string.paseo_local_service_install
                                }),
                                subtitle = when {
                                    localService.installing -> null
                                    version != null -> version
                                    !localService.prerequisitesReady -> stringResource(R.string.paseo_local_service_prerequisites)
                                    localService.legacyInstalled -> stringResource(R.string.paseo_local_service_legacy)
                                    else -> localService.compatibleVersion
                                },
                                icon = DsRoundedIcons.Download,
                                enabled = localService.prerequisitesReady && !localService.installing,
                                showChevron = !localService.installing,
                                trailing = if (localService.installing) {
                                    {
                                        DsButton(
                                            text = stringResource(R.string.accounts_ui_cancel),
                                            kind = DsButtonKind.SECONDARY,
                                            size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                                            minHeight = 34.dp,
                                            onClick = { ai.antigem.data.local.ComponentTasks.cancel("paseo:${localService.runtimeId}") },
                                        )
                                    }
                                } else null,
                                onClick = { showVersions = true }
                            )
                            PaseoVersionMenu(
                                expanded = showVersions,
                                current = localService.version,
                                runtimeId = localService.runtimeId,
                                compatible = localService.compatibleVersion,
                                installReady = localService.prerequisitesReady && !localService.installing,
                                backend = backend,
                                onDismiss = { showVersions = false },
                            )
                        }
                        if (localService.installing) {
                            ComponentTransferProgress(
                                label = stringResource(R.string.paseo_local_service_installing),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = AgclioDesign.spacing.lg)
                                    .padding(bottom = AgclioDesign.spacing.md),
                                processingLabel = localService.progress.takeIf { it.isNotBlank() },
                            )
                        }
                    }
                } else {
                    DsSettingsRow(
                        title = stringResource(if (connectionUnavailable) R.string.agclio_connection_retry else R.string.agclio_paseo_reconnect),
                        icon = DsRoundedIcons.Refresh,
                        onClick = backend::reconnect
                    )
                }
                else -> DsSettingsRow(
                    title = stringResource(if (connectionUnavailable) R.string.agclio_connection_retry else R.string.agclio_paseo_reconnect),
                    icon = DsRoundedIcons.Refresh,
                    onClick = backend::reconnect
                )
            }
        }
        }
        localService.error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        }

        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.agclio_paseo_startup_policy),
                options = listOf(
                    DsSegmentOption(PaseoStartupPolicy.DISCOVERY_ONLY, stringResource(R.string.agclio_paseo_on_demand)),
                    DsSegmentOption(PaseoStartupPolicy.MANAGED, stringResource(R.string.agclio_paseo_managed)),
                ),
                selected = saved.startupPolicy,
                onSelect = backend::setStartupPolicy,
            )
        }
        SettingsSectionFooter(
            if (saved.startupPolicy == PaseoStartupPolicy.MANAGED)
                stringResource(R.string.agclio_paseo_startup_managed)
            else stringResource(R.string.agclio_paseo_startup_demand)
        )
        val paseoContext = androidx.compose.ui.platform.LocalContext.current
        val paseoSandboxEnabled by remember(paseoContext) {
            ai.antigem.data.local.LocalCliSandboxPrefs.observeEnabled(
                paseoContext,
                ai.antigem.data.local.LocalCliSandboxAgent.PASEO
            )
        }.collectAsState()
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
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.agclio_paseo_ui_hosts),
                subtitle = if (hosts.isEmpty()) null else pluralStringResource(R.plurals.agclio_paseo_ui_host_count, hosts.size, hosts.size),
                icon = DsRoundedIcons.Link,
                showChevron = true,
                onClick = { page = PaseoSettingsPage.CONNECTION }
            )
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.agclio_paseo_diagnostics),
                icon = DsRoundedIcons.About,
                expanded = diagnosticsExpanded,
                onClick = { diagnosticsExpanded = !diagnosticsExpanded }
            )
            DsExpandableContent(expanded = diagnosticsExpanded) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    if (diagnostic == null) {
                        Text(stringResource(R.string.agclio_paseo_no_diagnostics), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val snapshot = diagnostic
                        Text(stringResource(R.string.agclio_paseo_diag_address,
                            stringResource(if (snapshot?.mode == PaseoConnectionMode.AUTO) R.string.agclio_paseo_auto else R.string.agclio_paseo_manual),
                            snapshot?.endpoint.orEmpty()), style = AgclioDesign.typography.rowSubtitle)
                        Text(stringResource(R.string.agclio_paseo_diag_connection,
                            stringResource(if (snapshot?.daemonOnline == true) R.string.agclio_paseo_online else R.string.agclio_paseo_offline),
                            stringResource(if (snapshot?.handshakeSuccessful == true) R.string.agclio_paseo_success else R.string.agclio_paseo_not_success),
                            stringResource(if (snapshot?.authenticationSuccessful == true) R.string.agclio_paseo_success else R.string.agclio_paseo_unconfirmed)),
                            style = AgclioDesign.typography.rowSubtitle)
                        Text(stringResource(R.string.agclio_paseo_diag_counts, snapshot?.workspaceCount ?: 0,
                            snapshot?.agentCount ?: 0, snapshot?.providerCount ?: 0), style = AgclioDesign.typography.rowSubtitle)
                        snapshot?.serverVersion?.let { ver ->
                            Text(stringResource(R.string.agclio_paseo_diag_version, ver, snapshot.protocolVersion?.toString() ?: "?"),
                                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        snapshot?.error?.let {
                            DsHintBanner(text = stringResource(R.string.agclio_paseo_diag_error, it), icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
                        }
                    }
                }
            }
        }
        }
        FeatureGuideRow(title = stringResource(R.string.agclio_paseo_guide), subtitle = stringResource(R.string.agclio_paseo_guide_subtitle), onClick = { showGuide = true })
        }
    }

    page?.let { currentPage ->
        SettingsSubPage(
            title = stringResource(currentPage.labelRes),
            onBack = { addHostExpanded = false; page = null },
            actions = if (currentPage == PaseoSettingsPage.CONNECTION) {
                {
                    DsTopBarExpandButton(
                        expanded = addHostExpanded,
                        onToggle = {
                            if (addHostExpanded) {
                                addHostExpanded = false
                            } else {
                                editingHostId = null
                                hostLabel = ""
                                hostConnection = ""
                                hostFormError = null
                                addHostExpanded = true
                            }
                        },
                        contentDescription = stringResource(R.string.agclio_paseo_add_host)
                    )
                }
            } else null
        ) {
            if (currentPage == PaseoSettingsPage.CONNECTION) {
                LaunchedEffect(backend) { backend.refreshHosts() }
                val missingAddressMessage = stringResource(R.string.agclio_paseo_missing_address)
                DsTopBarExpandCard(
                    expanded = addHostExpanded,
                    title = stringResource(R.string.agclio_paseo_add_host_title),
                    label = "paseo_add_host_card"
                ) {
                    DsTextField(
                        value = hostLabel,
                        onValueChange = { hostLabel = it },
                        label = stringResource(R.string.agclio_paseo_host_name),
                        singleLine = true,
                        placeholder = stringResource(R.string.agclio_paseo_ui_host_name_example),
                        colors = dsTextFieldColors(dsGroupedCardColor()),
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsTextField(
                        value = hostConnection,
                        onValueChange = { hostConnection = it; hostFormError = null },
                        label = stringResource(R.string.agclio_paseo_host_address),
                        singleLine = true,
                        isError = hostFormError != null,
                        supportingText = hostFormError,
                        placeholder = stringResource(R.string.agclio_paseo_ui_host_address_example),
                        colors = dsTextFieldColors(dsGroupedCardColor()),
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = stringResource(R.string.claude_providers_page_save),
                        primaryEnabled = hostConnection.isNotBlank(),
                        onSecondary = { addHostExpanded = false },
                        onPrimary = {
                            val conn = hostConnection.trim()
                            if (conn.isBlank()) {
                                hostFormError = missingAddressMessage
                                return@DsActionPair
                            }
                            backend.addHost(PaseoHostInput(connection = conn, label = hostLabel.trim().ifBlank { null }))
                            addHostExpanded = false
                        }
                    )
                }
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
                    DsHairlineDivider()
                    DsSettingsRow(title = stringResource(R.string.agclio_paseo_test_connection), icon = DsRoundedIcons.About, enabled = connectionTest?.success != null || connectionTest == null, onClick = backend::testConnection)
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
                        kind = DsButtonKind.PRIMARY,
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
                    DsHairlineDivider()
                    PaseoChoice(stringResource(R.string.agclio_paseo_model), selectedProvider?.models.orEmpty().filter { it.isSelectable }.map { it.id }, model.ifBlank { profile?.model.orEmpty() }) { value ->
                        model = value
                        profile = null
                        backend.setDefaultPaseoSelection(selectedProviderId, model, null)
                    }
                    DsHairlineDivider()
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
                if (connected && selectedProvider?.available == true) {
                    val cwd = defaultCwd
                    if (cwd != null) {
                        PaseoNativeProviderOptions(backend, selectedProviderId,
                            model.ifBlank { profile?.model.orEmpty() }.takeIf(String::isNotBlank),
                            cwd, selection, diagnostic?.endpoint)
                    } else {
                        Text(text = stringResource(R.string.agent_control_provider_options_hint), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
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
                    runCatching {
                        backend.saveConnectionConfig(saved.copy(
                            mode = mode,
                            endpoint = endpoint.trim(),
                            authMode = auth,
                            dataDirectory = dataDirectory.trim(),
                            password = password.ifBlank { saved.password }
                        ))
                    }.onSuccess { showLocalEditor = false }.onFailure { localSaveError = it.message }
                }
            },
        )
    }

    if (showHostDialog) {
        val missingAddressMessage = stringResource(R.string.agclio_paseo_missing_address)
        SettingsEditor(
            title = if (editingHostId == null) stringResource(R.string.agclio_paseo_add_host_title) else stringResource(R.string.agclio_paseo_edit_host_title),
            onBack = { showHostDialog = false },
            canSave = hostConnection.isNotBlank(),
            onSave = {
                val conn = hostConnection.trim()
                if (conn.isBlank()) {
                    hostFormError = missingAddressMessage
                    return@SettingsEditor
                }
                val targetId = editingHostId
                if (targetId == null) {
                    backend.addHost(PaseoHostInput(connection = conn, label = hostLabel.trim().ifBlank { null }))
                } else {
                    backend.updateHost(targetId, label = hostLabel.trim().ifBlank { null }, connection = conn)
                }
                showHostDialog = false
            }
        ) {
            DsTextField(value = hostLabel, onValueChange = { hostLabel = it }, label = stringResource(R.string.agclio_paseo_host_name), singleLine = true, placeholder = stringResource(R.string.agclio_paseo_ui_host_name_example), colors = dsTextFieldColors(dsGroupedCardColor()))
            DsTextField(value = hostConnection, onValueChange = { hostConnection = it; hostFormError = null }, label = stringResource(R.string.agclio_paseo_host_address), singleLine = true, isError = hostFormError != null, supportingText = hostFormError, placeholder = stringResource(R.string.agclio_paseo_ui_host_address_example), colors = dsTextFieldColors(dsGroupedCardColor()))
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
