package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsActionSheet
import ai.antigem.ui.designsystem.DsActionItem
import androidx.compose.runtime.produceState

import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalUriHandler

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.theme.AntiGemDesign

import ai.antigem.data.agent.paseo.PaseoAuthMode
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoHostInput
import ai.antigem.data.agent.paseo.PaseoStartupPolicy
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

private enum class PaseoSettingsPage(val labelRes: Int) {
    CONNECTION(R.string.agclio_paseo_connection), MODELS(R.string.agclio_paseo_defaults), DIAGNOSTICS(R.string.agclio_paseo_diagnostics)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PaseoSettingsScreen(backend: PaseoChatBackend) {
    val saved by backend.connectionConfig.collectAsState()
    val localService by backend.localService.collectAsState()
    val uriHandler = LocalUriHandler.current
    var showVersions by remember { mutableStateOf(false) }
    if (showVersions) {
        var attempts by remember { mutableStateOf(0) }
        val installed by produceState(emptyList<String>(), backend, localService.runtimeId, localService.version) {
            value = backend.installedLocalServiceVersions()
        }
        val choices by produceState<Result<List<String>>?>(null, backend, attempts) {
            value = null
            try {
                value = Result.success(backend.localServiceVersions())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                value = Result.failure(failure)
            }
        }
        DsActionSheet(onDismiss = { showVersions = false }) { launch ->
            DsSectionHeader(stringResource(R.string.shared_tools_online_versions, "Paseo"))
            Text("GitHub Releases · @getpaseo/cli", modifier = Modifier.padding(SettingsDesign.PageGutter),
                style = AntiGemDesign.typography.rowSubtitle)
            val result = choices
            if (result == null) DsLoadingRow(stringResource(R.string.shared_tools_loading))
            if (result?.isFailure == true) {
                DsHintBanner(text = result.exceptionOrNull()?.message.orEmpty(), tone = DsStatusTone.DANGER)
                DsActionItem(text = { Text(stringResource(R.string.shared_tools_retry)) }, onClick = { attempts++ })
            }
            val releases = (result?.getOrNull().orEmpty() + installed + localService.compatibleVersion).distinct()
            releases.forEach { release ->
                DsActionItem(text = {
                    Column {
                        Text(release)
                        if (release in installed) Text(stringResource(R.string.shared_tools_online_installed),
                            style = AntiGemDesign.typography.rowSubtitle)
                    }
                }, selected = localService.version == release,
                    enabled = localService.prerequisitesReady && !localService.installing && localService.version != release,
                    onClick = launch { backend.installLocalService(release) })
            }
        }
    }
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
    val startupTone = when {
        startupPhase == PaseoStartupPhase.FAILED -> DsStatusTone.DANGER
        startupPhase == PaseoStartupPhase.READY && providers.any { it.available } && toolsInjected == true -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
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
    val defaultWorkspace = workspaces.firstOrNull { it.id == selection.workspaceId }
    val defaultCwd = defaultWorkspace?.let { it.workspaceDirectory.ifBlank { it.projectRootPath } }?.takeIf(String::isNotBlank)

    var page by rememberSaveable { mutableStateOf<PaseoSettingsPage?>(null) }
    var expandedHosts by remember { mutableStateOf(emptySet<String>()) }
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsSectionHeader(stringResource(R.string.settings_group_service))
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = "Paseo",
                subtitle = saved.endpoint.takeIf { it.isNotBlank() },
                icon = DsRoundedIcons.Hub,
                trailing = {
                    DsStatusPill(startupLabel, tone = startupTone)
                }
            )
        }
        (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        }
        if (saved.mode == PaseoConnectionMode.AUTO) {
            DsSectionHeader(stringResource(R.string.paseo_local_service_title))
            DsSettingsGroup(2) { index ->
                if (index == 0) {
                    val version = localService.version
                    DsSettingsRow(
                        title = stringResource(when {
                            localService.installing -> R.string.paseo_local_service_installing
                            version != null -> R.string.paseo_local_service_installed
                            else -> R.string.paseo_local_service_install
                        }),
                        subtitle = when {
                            localService.installing -> localService.progress.ifBlank { localService.compatibleVersion }
                            version != null -> version
                            !localService.prerequisitesReady -> stringResource(R.string.paseo_local_service_prerequisites)
                            localService.legacyInstalled -> stringResource(R.string.paseo_local_service_legacy)
                            else -> localService.compatibleVersion
                        },
                        icon = if (version == null) DsRoundedIcons.Download else DsRoundedIcons.Hub,
                        enabled = localService.prerequisitesReady && !localService.installing,
                        showChevron = !localService.installing,
                        onClick = { showVersions = true }
                    )
                } else {
                    DsSettingsRow(title = stringResource(R.string.paseo_local_service_source),
                        subtitle = "getpaseo/paseo · GitHub Releases", showChevron = true,
                        leading = { ai.antigem.ui.components.ProviderBrandLogo("github", size = 24.dp) },
                        onClick = { uriHandler.openUri("https://github.com/getpaseo/paseo/releases") })
                }
            }
            if (localService.installing) DsLoadingRow(stringResource(R.string.paseo_local_service_installing))
            localService.error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
        DsSectionHeader(stringResource(R.string.settings_group_configuration))
        DsSettingsGroup(PaseoSettingsPage.entries.size) { index ->
            val item = PaseoSettingsPage.entries[index]
            DsSettingsRow(
                title = stringResource(item.labelRes),
                icon = when (item) {
                    PaseoSettingsPage.CONNECTION -> DsRoundedIcons.Link
                    PaseoSettingsPage.MODELS -> DsRoundedIcons.Model
                    PaseoSettingsPage.DIAGNOSTICS -> DsRoundedIcons.About
                },
                showChevron = true,
                onClick = { page = item }
            )
        }
        FeatureGuideRow(title = stringResource(R.string.agclio_paseo_guide), subtitle = stringResource(R.string.agclio_paseo_guide_subtitle), onClick = { showGuide = true })
    }

    page?.let { currentPage ->
        SettingsSubPage(title = stringResource(currentPage.labelRes), onBack = { page = null }) {
            val connectionUnavailable = !connected && (startupPhase == PaseoStartupPhase.IDLE || startupPhase == PaseoStartupPhase.FAILED || startupPhase == PaseoStartupPhase.READY)
            if (currentPage != PaseoSettingsPage.CONNECTION || !connectionUnavailable) {
                (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
                    DsHintBanner(text = it, tone = DsStatusTone.DANGER)
                }
            }

            if (currentPage == PaseoSettingsPage.CONNECTION) {
                if (connectionUnavailable) {
                    ai.antigem.ui.designsystem.DsConnectionNotice(
                        title = stringResource(R.string.agclio_connection_disconnected),
                        detail = (startupError ?: error)?.takeIf(String::isNotBlank),
                        actionLabel = stringResource(R.string.agclio_connection_retry),
                        onAction = backend::reconnect
                    )
                }
                DsSectionHeader(stringResource(R.string.agclio_paseo_daemon_connection))
                DsGroupedCard {
                    DsSettingsRow(
                        title = if (saved.mode == PaseoConnectionMode.AUTO) stringResource(R.string.agclio_paseo_auto_discovery) else stringResource(R.string.agclio_paseo_manual_host),
                        subtitle = saved.endpoint,
                        icon = DsRoundedIcons.Link,
                        trailing = {
                            DsStatusPill(startupLabel, tone = startupTone)
                        }
                    )
                    DsHairlineDivider()
                    DsSettingsRow(title = stringResource(R.string.agclio_paseo_edit_connection), icon = DsRoundedIcons.Edit, showChevron = true, onClick = {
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
                    if (!connectionUnavailable) {
                        DsHairlineDivider()
                        DsSettingsRow(title = stringResource(R.string.agclio_paseo_reconnect), icon = DsRoundedIcons.Refresh, onClick = backend::reconnect)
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
                    DsGroupedCard {
                        hosts.forEachIndexed { index, host ->
                            if (index > 0) DsHairlineDivider()
                            val isSelected = selection.hostId == host.registrationId
                            val expanded = host.registrationId in expandedHosts
                            DsDisclosureHeader(
                                title = host.label ?: host.targetDescription,
                                expanded = expanded,
                                onToggle = {
                                    expandedHosts = if (expanded) expandedHosts - host.registrationId else expandedHosts + host.registrationId
                                },
                                summary = if (isSelected) stringResource(R.string.agclio_paseo_selected_host_status, host.status) else host.status,
                                leading = { Icon(DsRoundedIcons.Hub, contentDescription = null, modifier = Modifier.size(DsRoundedIcons.settingsSize), tint = DsRoundedIcons.foreground()) }
                            )
                            DsExpandableContent(expanded = expanded) {
                                Column(Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                                    Mono(host.targetDescription)
                                    host.error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                                }
                                DsSettingsRow(
                                    title = if (isSelected) stringResource(R.string.agclio_paseo_current_host) else stringResource(R.string.agclio_paseo_switch_host),
                                    icon = DsRoundedIcons.Hub,
                                    trailing = if (isSelected) { { DsSelectionCheck() } } else null,
                                    enabled = !isSelected,
                                    onClick = {
                                        backend.selectHost(host.registrationId)
                                        backend.refreshHosts()
                                    }
                                )
                                DsSettingsRow(title = stringResource(R.string.agclio_paseo_edit), icon = DsRoundedIcons.Edit, showChevron = true, onClick = {
                                    editingHostId = host.registrationId
                                    hostLabel = host.label.orEmpty()
                                    hostConnection = host.targetDescription
                                    hostFormError = null
                                    showHostDialog = true
                                })
                                DsSettingsRow(title = stringResource(R.string.browser_screen_delete), icon = DsRoundedIcons.Delete, destructive = true, onClick = {
                                    hostToDelete = host.registrationId to (host.label ?: host.targetDescription)
                                })
                            }
                        }
                    }
                }
                DsSettingsGroup(2) { index ->
                    if (index == 0) DsSettingsRow(title = stringResource(R.string.agclio_paseo_add_host), icon = DsRoundedIcons.Add, showChevron = true, onClick = {
                        editingHostId = null
                        hostLabel = ""
                        hostConnection = ""
                        hostFormError = null
                        showHostDialog = true
                    })
                    else DsSettingsRow(title = stringResource(R.string.agclio_paseo_refresh_hosts), icon = DsRoundedIcons.Refresh, onClick = backend::refreshHosts)
                }

                DsSectionHeader(stringResource(R.string.agclio_paseo_startup_policy))
                SettingsContentCard {
                    SettingsSegments(
                        listOf(PaseoStartupPolicy.DISCOVERY_ONLY to stringResource(R.string.agclio_paseo_on_demand), PaseoStartupPolicy.MANAGED to stringResource(R.string.agclio_paseo_managed)),
                        saved.startupPolicy, backend::setStartupPolicy
                    )
                    Text(
                        if (saved.startupPolicy == PaseoStartupPolicy.MANAGED)
                            stringResource(R.string.agclio_paseo_startup_managed)
                        else stringResource(R.string.agclio_paseo_startup_demand),
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                key(saved.mode, saved.endpoint, saved.dataDirectory) {
                    PaseoToolsSetting(backend, connected)
                }
            }

            if (currentPage == PaseoSettingsPage.DIAGNOSTICS) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_connection_diagnostics))
                SettingsContentCard {
                    if (diagnostic == null) {
                        DsEmptyState(icon = DsRoundedIcons.About, title = stringResource(R.string.agclio_paseo_no_diagnostics))
                    } else {
                        val snapshot = diagnostic
                        Text(stringResource(R.string.agclio_paseo_diag_address,
                            stringResource(if (snapshot?.mode == PaseoConnectionMode.AUTO) R.string.agclio_paseo_auto else R.string.agclio_paseo_manual),
                            snapshot?.endpoint.orEmpty()), style = AntiGemDesign.typography.rowSubtitle)
                        Text(stringResource(R.string.agclio_paseo_diag_connection,
                            stringResource(if (snapshot?.daemonOnline == true) R.string.agclio_paseo_online else R.string.agclio_paseo_offline),
                            stringResource(if (snapshot?.handshakeSuccessful == true) R.string.agclio_paseo_success else R.string.agclio_paseo_not_success),
                            stringResource(if (snapshot?.authenticationSuccessful == true) R.string.agclio_paseo_success else R.string.agclio_paseo_unconfirmed)),
                            style = AntiGemDesign.typography.rowSubtitle)
                        Text(stringResource(R.string.agclio_paseo_diag_counts, snapshot?.workspaceCount ?: 0,
                            snapshot?.agentCount ?: 0, snapshot?.providerCount ?: 0), style = AntiGemDesign.typography.rowSubtitle)
                        snapshot?.serverVersion?.let { ver ->
                            Text(stringResource(R.string.agclio_paseo_diag_version, ver, snapshot.protocolVersion?.toString() ?: "?"),
                                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        snapshot?.serverFeatures?.takeIf { it.isNotEmpty() }?.let {
                            Text(stringResource(R.string.agclio_paseo_diag_features, it.sorted().joinToString(", ")),
                                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        snapshot?.unsupportedOperations?.takeIf { it.isNotEmpty() }?.let {
                            DsHintBanner(text = stringResource(R.string.agclio_paseo_diag_unsupported, it.joinToString(", ")),
                                icon = DsRoundedIcons.Warning, tone = DsStatusTone.WARNING)
                        }
                        snapshot?.error?.let {
                            DsHintBanner(text = stringResource(R.string.agclio_paseo_diag_error, it), icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
                        }
                    }
                }
            }

            if (currentPage == PaseoSettingsPage.MODELS) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_new_agent_defaults))
                DsGroupedCard {
                    PaseoChoice("Provider", providers.filter { it.available }.map { it.id }, selectedProviderId) { value ->
                        provider = value
                        model = ""
                        profile = null
                        backend.setDefaultPaseoSelection(provider, null, null)
                    }
                    DsHairlineDivider()
                    PaseoChoice(stringResource(R.string.agclio_paseo_model), selectedProvider?.models.orEmpty().map { it.id }, model.ifBlank { profile?.model.orEmpty() }) { value ->
                        model = value
                        profile = null
                        backend.setDefaultPaseoSelection(selectedProviderId, model, null)
                    }
                    DsHairlineDivider()
                    val availableProfiles = profiles.filter { candidate ->
                        providers.any { it.id == candidate.provider && it.available }
                    }.distinctBy { it.id }
                    DsAnchoredChoiceRow(
                        title = "Agent Profile",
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
                if (connected && selectedProvider?.available == true) {
                    val cwd = defaultCwd
                    if (cwd != null) {
                        PaseoNativeProviderOptions(backend, selectedProviderId,
                            model.ifBlank { profile?.model.orEmpty() }.takeIf(String::isNotBlank),
                            cwd, selection, diagnostic?.endpoint)
                    } else {
                        DsHintBanner(text = "选择 Paseo 工作区后可读取该 Provider 的原生选项。")
                    }
                }
            }
        }
    }

    if (showLocalEditor) {
        val invalidEndpointMessage = stringResource(R.string.agclio_paseo_invalid_endpoint)
        SettingsEditor(
            title = stringResource(R.string.agclio_paseo_edit_connection),
            onBack = { showLocalEditor = false },
            canSave = mode == PaseoConnectionMode.AUTO || endpoint.isNotBlank(),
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
            }
        ) {
            DsSectionHeader(stringResource(R.string.agclio_paseo_connection_mode))
            SettingsSegments(listOf(PaseoConnectionMode.AUTO to stringResource(R.string.agclio_paseo_auto), PaseoConnectionMode.MANUAL to stringResource(R.string.agclio_paseo_manual)), mode, { mode = it })
            DsTextField(value = endpoint, onValueChange = { endpoint = it }, label = stringResource(R.string.agclio_paseo_endpoint), singleLine = true)
            DsSectionHeader(stringResource(R.string.agclio_paseo_auth_mode))
            SettingsSegments(listOf(
                PaseoAuthMode.LOCAL_CREDENTIAL to stringResource(R.string.agclio_paseo_local_credential),
                PaseoAuthMode.PASSWORD to stringResource(R.string.agclio_paseo_password),
                PaseoAuthMode.NONE to stringResource(R.string.agclio_paseo_no_auth)
            ), auth, { auth = it })
            if (auth == PaseoAuthMode.PASSWORD) {
                DsPasswordField(value = password, onValueChange = { password = it }, label = stringResource(R.string.agclio_paseo_daemon_password),
                    showDescription = stringResource(R.string.agclio_paseo_show_password), hideDescription = stringResource(R.string.agclio_paseo_hide_password))
            }
            if (auth == PaseoAuthMode.LOCAL_CREDENTIAL) {
                DsTextField(value = dataDirectory, onValueChange = { dataDirectory = it }, label = stringResource(R.string.agclio_paseo_data_directory), singleLine = true)
            }
            localSaveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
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
            DsTextField(value = hostLabel, onValueChange = { hostLabel = it }, label = stringResource(R.string.agclio_paseo_host_name), singleLine = true)
            DsTextField(value = hostConnection, onValueChange = { hostConnection = it; hostFormError = null }, label = stringResource(R.string.agclio_paseo_host_address), singleLine = true, isError = hostFormError != null, supportingText = hostFormError)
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
        FeatureGuideDialog(title = stringResource(R.string.agclio_paseo_guide), onDismiss = { showGuide = false }) {
            DsGroupedCard {
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsSectionHeader(stringResource(R.string.agclio_paseo_guide_connection))
                    Hint(stringResource(R.string.agclio_paseo_guide_auto))
                    Hint(stringResource(R.string.agclio_paseo_guide_manual))
                    Hint(stringResource(R.string.agclio_paseo_guide_test))
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsSectionHeader(stringResource(R.string.agclio_paseo_guide_startup))
                    Hint(stringResource(R.string.agclio_paseo_guide_demand))
                    Hint(stringResource(R.string.agclio_paseo_guide_managed))
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsSectionHeader(stringResource(R.string.agclio_paseo_guide_tools))
                    Hint(stringResource(R.string.agclio_paseo_guide_tools_desc))
                }
            }
        }
    }
}

@Composable
private fun PaseoToolsSetting(backend: PaseoChatBackend, connected: Boolean) {
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val timeoutMessage = stringResource(R.string.agclio_paseo_tools_timeout)
    val errorMessage = stringResource(R.string.agclio_paseo_tools_error)

    suspend fun load(next: Boolean? = null) {
        busy = true
        failure = null
        try {
            enabled = backend.orchestrationEnabled(next)
        } catch (_: TimeoutCancellationException) {
            failure = timeoutMessage
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: errorMessage
        } finally {
            busy = false
        }
    }

    LaunchedEffect(connected) {
        enabled = null
        if (connected) load()
    }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = stringResource(R.string.agclio_paseo_inject_tools),
            subtitle = if (!connected) stringResource(R.string.agclio_paseo_connect_first) else if (busy) stringResource(R.string.agclio_paseo_tools_busy) else if (enabled == null) stringResource(R.string.agclio_paseo_tools_unknown) else stringResource(R.string.agclio_paseo_tools_description),
            trailing = {
                DsSwitch(checked = enabled == true, enabled = connected && enabled != null && !busy,
                    onCheckedChange = { next -> scope.launch { load(next) } })
            }
        )
    }
    failure?.let {
        DsHintBanner(
            text = it,
            icon = DsRoundedIcons.Error,
            tone = DsStatusTone.DANGER,
            actionLabel = if (connected && !busy) stringResource(R.string.agclio_paseo_retry_read) else null,
            onAction = if (connected && !busy) { { scope.launch { load() } } } else null
        )
    }
}

private fun isValidWsEndpoint(endpoint: String): Boolean {
    val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
    return uri.scheme in setOf("ws", "wss") && !uri.host.isNullOrBlank()
}

/** The daemon supplies both the control definitions and their effective values. */
@Composable
private fun PaseoNativeProviderOptions(
    backend: PaseoChatBackend,
    provider: String,
    model: String?,
    cwd: String,
    selection: ai.antigem.data.agent.paseo.PaseoSelectionState,
    endpoint: String?
) {
    val result by produceState<Result<org.json.JSONObject>?>(null, backend, provider, model, cwd, selection, endpoint) {
        value = null
        value = try {
            Result.success(backend.readDefaultProviderControls(provider, model, cwd))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    DsSectionHeader("原生 Provider 选项", subtitle = cwd)
    val response = result?.getOrNull()
    if (result == null) {
        DsLoadingRow("读取原生选项…")
        return
    }
    result?.exceptionOrNull()?.let {
        DsHintBanner(text = it.message ?: "无法读取 Provider 原生选项。", tone = DsStatusTone.WARNING)
    }
    val controls = response?.optJSONArray("controls")
    val options = response?.optJSONObject("options")
    if (response != null && (controls == null || controls.length() == 0)) {
        Text("当前 Provider 未返回额外选项。", style = AntiGemDesign.typography.rowSubtitle)
    }
    if (controls != null && controls.length() > 0) DsGroupedCard {
        for (index in 0 until controls.length()) {
            val control = controls.optJSONObject(index) ?: continue
            val key = control.optString("key")
            val title = control.optString("label", key)
            val description = control.optString("description").takeIf(String::isNotBlank)
            val effective = options?.opt(key) ?: control.opt("defaultValue")
            when (control.optString("type")) {
                "toggle" -> {
                    if (index > 0) DsHairlineDivider()
                    DsSettingsRow(title = title, subtitle = description, trailing = {
                        DsSwitch(checked = effective == true, enabled = effective is Boolean,
                            onCheckedChange = { backend.setDefaultProviderOption(provider, model, key, it) })
                    })
                }
                "select" -> {
                    val choices = control.optJSONArray("choices") ?: continue
                    val rows = (0 until choices.length()).mapNotNull { n ->
                        choices.optJSONObject(n)?.let { choice ->
                            DsSegmentOption(value = choice.getString("value"), label = choice.getString("label"))
                        }
                    }
                    if (index > 0) DsHairlineDivider()
                    DsAnchoredChoiceRow(title = title, options = rows, selected = effective as? String ?: "",
                        onSelect = { backend.setDefaultProviderOption(provider, model, key, it) })
                    description?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle,
                        modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter)) }
                }
            }
        }
    }
}

@Composable
private fun PaseoChoice(label: String, values: List<String>, selected: String, onSelected: (String) -> Unit) {
    val options = remember(values) { values.map { DsSegmentOption(value = it, label = it) } }
    DsAnchoredChoiceRow(
        title = label,
        options = options,
        selected = selected,
        onSelect = onSelected
    )
}
