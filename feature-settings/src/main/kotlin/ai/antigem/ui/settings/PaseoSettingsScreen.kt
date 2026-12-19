package ai.antigem.ui.settings

import ai.antigem.ui.components.openAgentSignInBrowser
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsAnchoredChoiceMenu
import ai.antigem.ui.designsystem.DsChoiceMenuOption
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.produceState

import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.core.resources.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalUriHandler

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.theme.AgclioDesign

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties
import ai.antigem.ui.designsystem.DsMorphingContent

private enum class PaseoSettingsPage(val labelRes: Int) {
    CONNECTION(R.string.agclio_paseo_connection), MODELS(R.string.agclio_paseo_defaults)
}

@OptIn(ExperimentalLayoutApi::class)
/**
 * Version choices for the local Paseo service.
 *
 * Few options with very short labels, so this is an anchored menu next to the row it changes —
 * not a page-sized picker that costs more to open than the choice itself.
 */
/**
 * Version choices for the local Paseo service: few short labels, so it uses the shared
 * short-option menu instead of a page-sized picker.
 */
@Composable
private fun PaseoVersionMenu(
    expanded: Boolean,
    current: String?,
    runtimeId: String?,
    compatible: String,
    installReady: Boolean,
    backend: PaseoChatBackend,
    onDismiss: () -> Unit,
) {
    var attempts by remember { mutableStateOf(0) }
    val choices by produceState<Result<List<String>>?>(null, backend, attempts) {
        value = null
        value = runCatching { backend.localServiceVersions() }
    }
    var installed by remember(backend, runtimeId) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(backend, runtimeId, expanded, attempts) {
        if (expanded) {
            installed = runCatching { backend.installedLocalServiceVersions() }.getOrElse { failure ->
                if (failure is CancellationException) throw failure
                emptyList()
            }
        }
    }
    val result = choices
    val releases = remember(result, installed, compatible) {
        (result?.getOrNull().orEmpty() + installed + compatible).distinct()
    }
    DsAnchoredChoiceMenu(
        expanded = expanded,
        options = releases.map { release ->
            DsChoiceMenuOption(
                id = release,
                label = release,
                subtitle = if (release in installed) stringResource(R.string.shared_tools_online_installed) else null,
                enabled = installReady,
            )
        },
        selectedId = current,
        onSelect = { release -> backend.installLocalService(release) },
        onDismissRequest = onDismiss,
        loading = result == null,
        loadingLabel = stringResource(R.string.shared_tools_loading),
        errorText = result?.exceptionOrNull()?.message,
        retryLabel = stringResource(R.string.shared_tools_retry),
        onRetry = { attempts++ },
    )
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
                    Box {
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
                            icon = DsRoundedIcons.Download,
                            enabled = localService.prerequisitesReady && !localService.installing,
                            showChevron = !localService.installing,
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
        if (localService.installing) ComponentTransferProgress(label = stringResource(R.string.paseo_local_service_installing))
        localService.error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        }

        SettingsSection(
            title = stringResource(R.string.agclio_paseo_startup_policy),
            footer = if (saved.startupPolicy == PaseoStartupPolicy.MANAGED)
                stringResource(R.string.agclio_paseo_startup_managed)
            else stringResource(R.string.agclio_paseo_startup_demand)
        ) {
            SettingsContentCard {
                SettingsSegments(
                    listOf(PaseoStartupPolicy.DISCOVERY_ONLY to stringResource(R.string.agclio_paseo_on_demand), PaseoStartupPolicy.MANAGED to stringResource(R.string.agclio_paseo_managed)),
                    saved.startupPolicy, backend::setStartupPolicy
                )
            }
        }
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
        SettingsSubPage(title = stringResource(currentPage.labelRes), onBack = { page = null }) {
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
                DsSettingsGroup(1) {
                    DsSettingsRow(title = stringResource(R.string.agclio_paseo_add_host), icon = DsRoundedIcons.Add, showChevron = true, onClick = {
                        editingHostId = null
                        hostLabel = ""
                        hostConnection = ""
                        hostFormError = null
                        showHostDialog = true
                    })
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
            DsExpandableContent(expanded = mode == PaseoConnectionMode.MANUAL) {
                DsTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it; localSaveError = null },
                    label = stringResource(R.string.agclio_paseo_endpoint),
                    placeholder = "http://127.0.0.1:8787",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                )
            }
            DsSectionHeader(stringResource(R.string.agclio_paseo_auth_mode))
            SettingsSegments(listOf(
                PaseoAuthMode.LOCAL_CREDENTIAL to stringResource(R.string.agclio_paseo_local_credential),
                PaseoAuthMode.PASSWORD to stringResource(R.string.agclio_paseo_password),
                PaseoAuthMode.NONE to stringResource(R.string.agclio_paseo_no_auth)
            ), auth, { auth = it })
            val authOrder = listOf(PaseoAuthMode.LOCAL_CREDENTIAL, PaseoAuthMode.PASSWORD, PaseoAuthMode.NONE)
            DsMorphingContent(
                targetState = auth,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to -> authOrder.indexOf(to).compareTo(authOrder.indexOf(from)) },
                label = "paseo_auth_mode_fields"
            ) { selectedAuth ->
                when (selectedAuth) {
                    PaseoAuthMode.PASSWORD -> DsPasswordField(
                        value = password,
                        onValueChange = { password = it },
                        label = stringResource(R.string.agclio_paseo_daemon_password),
                        showDescription = stringResource(R.string.agclio_paseo_show_password),
                        hideDescription = stringResource(R.string.agclio_paseo_hide_password)
                    )
                    PaseoAuthMode.LOCAL_CREDENTIAL -> DsTextField(
                        value = dataDirectory,
                        onValueChange = { dataDirectory = it },
                        label = stringResource(R.string.agclio_paseo_data_directory),
                        singleLine = true,
                        placeholder = stringResource(R.string.agclio_paseo_ui_data_dir_example),
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                    )
                    PaseoAuthMode.NONE -> {}
                }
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
            DsTextField(value = hostLabel, onValueChange = { hostLabel = it }, label = stringResource(R.string.agclio_paseo_host_name), singleLine = true, placeholder = stringResource(R.string.agclio_paseo_ui_host_name_example), colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            DsTextField(value = hostConnection, onValueChange = { hostConnection = it; hostFormError = null }, label = stringResource(R.string.agclio_paseo_host_address), singleLine = true, isError = hostFormError != null, supportingText = hostFormError, placeholder = stringResource(R.string.agclio_paseo_ui_host_address_example), colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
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
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsSectionHeader(stringResource(R.string.agclio_paseo_guide_connection))
                    Hint(stringResource(R.string.agclio_paseo_guide_auto))
                    Hint(stringResource(R.string.agclio_paseo_guide_manual))
                    Hint(stringResource(R.string.agclio_paseo_guide_test))
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsSectionHeader(stringResource(R.string.agclio_paseo_guide_startup))
                    Hint(stringResource(R.string.agclio_paseo_guide_demand))
                    Hint(stringResource(R.string.agclio_paseo_guide_managed))
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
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
    val result by produceState<Result<List<ai.antigem.data.agent.paseo.PaseoOptionControl>>?>(null, backend, provider, model, cwd, selection, endpoint) {
        value = null
        value = try {
            Result.success(backend.readDefaultProviderControls(provider, model, cwd))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
        DsSectionHeader(stringResource(R.string.agent_control_provider_options))
        if (cwd.isNotBlank()) {
            Text(
                text = cwd,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
    val response = result?.getOrNull()
    if (result == null) {
        DsLoadingRow(stringResource(R.string.agclio_paseo_ui_loading_options))
        return
    }
    result?.exceptionOrNull()?.let {
        DsHintBanner(text = it.message ?: stringResource(R.string.agent_control_provider_options_failed), tone = DsStatusTone.WARNING)
    }
    if (response != null && response.isEmpty()) {
        Text(stringResource(R.string.agent_control_provider_options_empty), style = AgclioDesign.typography.rowSubtitle)
    }
    if (!response.isNullOrEmpty()) {
        val nativeById = response.associateBy { it.key }
        ai.antigem.ui.components.AgentCapabilitySettings(
            controls = response.mapNotNull { it.toAgentControl(ai.antigem.data.agent.AgentControlScope.GLOBAL) },
            onSelect = { id, choice ->
                nativeById[id]?.nativeChoiceValue(choice)?.let { value ->
                    backend.setDefaultProviderOption(provider, model, id, value)
                }
            }
        )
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
