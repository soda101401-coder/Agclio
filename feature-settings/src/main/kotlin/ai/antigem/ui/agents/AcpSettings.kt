package ai.antigem.ui.agents

import android.app.Application
import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpAgentInstaller
import ai.antigem.data.agent.acp.AcpCatalogEntry
import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.agent.acp.AcpInstallState
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedTools
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.ComponentTransferProgress
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.settings.SettingsSwitch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsExpandableContent

internal data class AcpRowAction(
    val title: String,
    val subtitle: String? = null,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val destructive: Boolean = false,
    val showChevron: Boolean = true,
    val enabled: Boolean = true,
    val progress: (@Composable () -> Unit)? = null,
    val onClick: () -> Unit,
)

internal data class BuiltInAcpDownloadInfo(
    val binary: String,
    val url: String,
    val label: String,
)

internal fun builtInAcpDownloadInfo(agent: AgentKind): BuiltInAcpDownloadInfo? = when (agent) {
    AgentKind.CODEX -> BuiltInAcpDownloadInfo(
        binary = "codex-acp",
        url = "https://github.com/agentclientprotocol/codex-acp",
        label = "下载 codex-acp",
    )
    AgentKind.OPENCODE -> BuiltInAcpDownloadInfo(
        binary = "opencode",
        url = "https://opencode.ai/docs/cli/",
        label = "安装 OpenCode CLI",
    )
    AgentKind.AGY -> BuiltInAcpDownloadInfo(
        binary = "agy",
        url = "https://antigravity.google",
        label = "获取 Antigravity CLI",
    )
    AgentKind.CLAUDE -> BuiltInAcpDownloadInfo(
        binary = "claude-agent-acp",
        url = "https://github.com/zed-industries/claude-code-acp",
        label = "安装 Claude Code ACP",
    )
    AgentKind.DSH -> BuiltInAcpDownloadInfo(
        binary = "dsh",
        url = "https://github.com/deepseek-ai",
        label = "安装 DeepSeek Harness",
    )
}

/** Per-agent transport mode row (Native / ACP) embedded inside each Agent's own settings hub. */
@Composable
internal fun AgentTransportModeSection(agent: AgentKind) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpSessionFacade.get(context.applicationContext as Application) }
    val builtIn = AcpPreferences.builtIn(agent)
    val nativeLabel = stringResource(R.string.agclio_acp_overview_native)
    val options = buildList {
        add("" to nativeLabel)
        if (builtIn != null) add("acp" to "ACP")
    }
    if (options.size <= 1) return

    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val managedAgy = LocalCliJobs.available(context) &&
        RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
    var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }

    val completion = cliJobs.mapValues { (_, job) -> job.inventoryRevision }
    val builtInInstalled by produceState<Boolean?>(null, builtIn, runtime, selected, completion) {
        value = null
        val command = builtIn?.command?.firstOrNull() ?: return@produceState
        if (selected == "acp") {
            value = if (!runtime.isInstalled) false
            else SharedTools.inspectSelectedExecutables(context, runtime, listOf(command))?.containsKey(command)
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        DsOptionRow(
            title = stringResource(R.string.agclio_acp_overview_transport),
            options = options.map { (id, label) -> DsSegmentOption(id, label) },
            selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
            onSelect = { id ->
                preferences.select(agent, id)
                selected = id
            },
        )
        val guide = builtInAcpDownloadInfo(agent)
        val showMissingNotice = selected == "acp" && builtInInstalled == false &&
            !(agent == AgentKind.AGY && managedAgy) && guide != null
        DsExpandableContent(expanded = showMissingNotice) {
            if (guide != null) {
                Box(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                    ai.antigem.ui.designsystem.DsConnectionNotice(
                        title = stringResource(R.string.agclio_connection_disconnected),
                        detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                        actionLabel = stringResource(R.string.agclio_connection_install_guide),
                        onAction = { runCatching { uriHandler.openUri(guide.url) } }
                    )
                }
            }
        }
    }
}

@Composable
internal fun AcpSettings(enabled: Set<AgentKind>, showBuiltInModes: Boolean = true) {
    val context = LocalContext.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpSessionFacade.get(context.applicationContext as Application) }
    val allProviders by preferences.providers.collectAsStateWithLifecycle()
    val sharedToolStates by SharedTools.states.collectAsStateWithLifecycle()
    val currentRuntime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val installSelection=preferences.captureRegistrySelection()
    val installStates by remember(context,installSelection){AcpAgentInstaller.observe(context,installSelection)}.collectAsStateWithLifecycle(initialValue=emptyMap())
    val providers = allProviders.filter { it.detectedRuntimeId == null || it.detectedRuntimeId == currentRuntime.id }
    val nodeToolState = sharedToolStates[SharedTool.NODE]
    val uvToolState = sharedToolStates[SharedTool.UV]
    val envCheckRevision = (nodeToolState?.inventoryRevision ?: 0) + (uvToolState?.inventoryRevision ?: 0)

    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val cliRevisions = cliJobs.mapValues { (_, job) -> job.inventoryRevision }
    var resumeRevision by remember { mutableStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeRevision++ }
    val commands = buildSet {
        addAll(listOf("npm", "npx", "uv", "uvx"))
        providers.mapNotNullTo(this) { it.command.firstOrNull()?.trim()?.takeIf(String::isNotBlank) }
        if (showBuiltInModes) enabled.mapNotNullTo(this) { AcpPreferences.builtIn(it)?.command?.firstOrNull() }
    }
    val installRevisions = installStates.mapValues { (_, state) -> state.revision }
    val currentDistro = RuntimeEnvironments.independentDistro(currentRuntime)
    val phases by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val executorRevision by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val executableOwner = Triple(currentRuntime.identity, currentDistro?.let { phases[it]?.phase }, executorRevision)
    val observedExecutables by produceState(
        initialValue = executableOwner to (null as Map<String, String>?),
        executableOwner, commands, cliRevisions, envCheckRevision, resumeRevision, installRevisions,
    ) {
        value = executableOwner to null
        value = executableOwner to SharedTools.inspectSelectedExecutables(context, currentRuntime, commands)
    }
    val executables = observedExecutables.takeIf { it.first == executableOwner }?.second
    val runtimeReady = currentRuntime.isInstalled && currentRuntime.supportsStdio
    val hasNode = executables?.let { "npm" in it && "npx" in it } == true
    val hasUv = executables?.let { "uv" in it || "uvx" in it } == true
    val isMusl = currentRuntime.capabilities.libc == RuntimeLibc.MUSL
    val runtimeLabel = RuntimeEnvironments.independentDistro(currentRuntime)?.title
        ?: currentRuntime.id.substringAfterLast(':')
    val scope = rememberCoroutineScope()

    var detailProviderId by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<AcpProvider?>(null) }
    var editingExpandAdvanced by remember { mutableStateOf(false) }
    var accountTarget by remember { mutableStateOf<AcpProvider?>(null) }
    var deleting by remember { mutableStateOf<AcpProvider?>(null) }
    val initialCatalog = remember { backend.cachedCatalog().orEmpty() }
    var discovered by remember(currentRuntime.id) {
        mutableStateOf(emptyList<AcpProvider>())
    }
    var catalog by remember { mutableStateOf(initialCatalog) }
    var registryLoaded by remember { mutableStateOf(initialCatalog.isNotEmpty()) }
    var registryAvailable by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }

    fun runAction(action: suspend () -> String) {
        checking = true
        status = null
        scope.launch {
            try {
                status = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                status = failure.message ?: context.getString(R.string.agclio_acp_overview_probe_failed)
            } finally {
                checking = false
            }
        }
    }

    suspend fun syncCatalogAndLocal(forceRefresh: Boolean): String = coroutineScope {
        val initialKnownCatalog = catalog
        val catalogDeferred = async {
            val result = backend.fetchCatalog(forceRefresh = forceRefresh)
            catalog = result.catalog
            registryAvailable = result.registryAvailable
            registryLoaded = true
            result
        }
        suspend fun runLocalScan(entries: List<AcpCatalogEntry>): Result<List<AcpProvider>> = try {
            val found = backend.scanLocalProviders(entries)
            discovered = found
            Result.success(found)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        val localDeferred = async { runLocalScan(initialKnownCatalog) }
        val catalogResult = catalogDeferred.await()
        val initialLocalResult = localDeferred.await()
        val finalLocalResult = if (catalogResult.catalog != initialKnownCatalog && initialLocalResult.isSuccess) {
            runLocalScan(catalogResult.catalog)
        } else {
            initialLocalResult
        }
        val source = if (catalogResult.registryAvailable) {
            context.getString(R.string.agclio_acp_overview_registry_count, catalogResult.catalog.size)
        } else context.getString(R.string.agclio_acp_overview_offline_catalog)
        val localSummary = finalLocalResult.fold(
            onSuccess = { context.getString(R.string.agclio_acp_overview_local_count, it.size) },
            onFailure = { context.getString(R.string.agclio_acp_overview_local_unavailable) },
        )
        context.getString(R.string.agclio_acp_overview_refreshed, localSummary, source)
    }

    LaunchedEffect(currentRuntime.id, currentRuntime.isInstalled, envCheckRevision, resumeRevision) {
        checking = true
        try {
            syncCatalogAndLocal(forceRefresh = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (catalog.isEmpty()) registryAvailable = false
            status = failure.message
        } finally {
            registryLoaded = true
            checking = false
        }
    }

    val enabledBuiltInList = AgentKind.entries.filter { it in enabled }
    val enabledList = if (showBuiltInModes) enabledBuiltInList else emptyList()
    if (showBuiltInModes && enabledList.isEmpty() && providers.isEmpty()) return

    val catalogById = remember(catalog) { catalog.associateBy { it.id } }
    val providersByRegistryId = remember(providers) {
        providers.mapNotNull { p -> p.registryId?.let { it to p } }.toMap()
    }

    if (showBuiltInModes) Spacer(Modifier.height(16.dp))

    // Built-in per-agent protocol switches (only when showBuiltInModes = true)
    if (enabledList.isNotEmpty()) {
        AcpBuiltInModesCard(
            enabledList = enabledList,
            preferences = preferences,
            backend = backend,
            runtime = currentRuntime,
            executables = executables,
            discovered = discovered,
            registryLoaded = registryLoaded,
            checking = checking,
        )
    }

    ai.antigem.ui.designsystem.DsSectionHeader(
        title = stringResource(R.string.agclio_acp_overview_title),
        subtitle = stringResource(R.string.agclio_acp_overview_counts, providers.size, catalog.size),
    )
    if (!runtimeReady) {
        DsHintBanner(text = stringResource(R.string.agclio_acp_overview_install_linux), tone = DsStatusTone.WARNING)
    }

    status?.let { msg ->
        DsHintBanner(text = msg, tone = DsStatusTone.NEUTRAL)
    }

    val addProviderLabel = stringResource(R.string.agclio_acp_overview_add)
    val nodeName = "Node.js"
    val uvName = "uv"
    val nodeLabel = if (nodeToolState?.running == true) nodeName
        else stringResource(R.string.agclio_acp_overview_install_node)
    val uvLabel = if (uvToolState?.running == true) uvName
        else stringResource(R.string.agclio_acp_overview_install_uv)
    val nodeDetail = stringResource(R.string.agclio_acp_overview_node_detail)
    val uvDetail = stringResource(R.string.agclio_acp_overview_uv_detail)
    val topActions = buildList {
        add(
            AcpRowAction(
                title = addProviderLabel,
                icon = DsRoundedIcons.Add,
                onClick = { editing = AcpProvider(AcpPreferences.newId(), "", emptyList()) },
            )
        )
        if (runtimeReady && executables != null && !hasNode && SharedTools.supported(context)) {
            val nodeBusy = nodeToolState?.running == true
            add(
                AcpRowAction(
                    title = nodeLabel,
                    subtitle = nodeDetail.takeUnless { nodeBusy },
                    icon = DsRoundedIcons.Download,
                    enabled = !nodeBusy,
                    showChevron = !nodeBusy,
                    progress = if (nodeBusy) {
                        {
                            ComponentTransferProgress(
                                label = stringResource(R.string.component_transfer_installing_named, nodeName),
                                downloaded = nodeToolState?.downloadedBytes,
                                total = nodeToolState?.totalBytes,
                                processingLabel = if (nodeToolState?.extracting == true) stringResource(R.string.component_transfer_unpacking) else null,
                            )
                        }
                    } else null,
                    onClick = { SharedTools.install(context, SharedTool.NODE) },
                )
            )
        }
        if (runtimeReady && executables != null && !hasUv && SharedTools.supported(context)) {
            val uvBusy = uvToolState?.running == true
            add(
                AcpRowAction(
                    title = uvLabel,
                    subtitle = uvDetail.takeUnless { uvBusy },
                    icon = DsRoundedIcons.Download,
                    enabled = !uvBusy,
                    showChevron = !uvBusy,
                    progress = if (uvBusy) {
                        {
                            ComponentTransferProgress(
                                label = stringResource(R.string.component_transfer_installing_named, uvName),
                                downloaded = uvToolState?.downloadedBytes,
                                total = uvToolState?.totalBytes,
                                processingLabel = if (uvToolState?.extracting == true) stringResource(R.string.component_transfer_unpacking) else null,
                            )
                        }
                    } else null,
                    onClick = { SharedTools.install(context, SharedTool.UV) },
                )
            )
        }
    }
    var showDiagnostics by remember { mutableStateOf(false) }
    val libcLabel = if (isMusl) "musl" else "glibc"
    val totalTopCount = topActions.size + if (runtimeReady) 1 else 0
    DsSettingsGroup(totalTopCount, dividerStartIndent = 54.dp) { idx ->
        if (idx < topActions.size) {
            val action = topActions[idx]
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = action.title,
                    subtitle = action.subtitle,
                    icon = action.icon,
                    destructive = action.destructive,
                    showChevron = action.showChevron,
                    enabled = action.enabled,
                    onClick = action.onClick,
                )
                action.progress?.let { progressBar ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg)
                            .padding(bottom = AgclioDesign.spacing.md)
                    ) {
                        progressBar()
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_paseo_diagnostics),
                    icon = DsRoundedIcons.About,
                    expanded = showDiagnostics,
                    onClick = { showDiagnostics = !showDiagnostics },
                )
                DsExpandableContent(expanded = showDiagnostics) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        Text(
                            text = "$runtimeLabel · $libcLabel",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (executables != null) {
                            Text(
                                text = listOf(
                                    stringResource(if (hasNode) R.string.agclio_acp_overview_node_ready else R.string.agclio_acp_overview_node_missing),
                                    stringResource(if (hasUv) R.string.agclio_acp_overview_uv_ready else R.string.agclio_acp_overview_uv_missing),
                                ).joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isMusl) {
                            Text(
                                text = stringResource(R.string.agclio_acp_overview_alpine_guide),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    val runningSessionsByProvider by remember(backend) { backend.runningSessionCounts() }
        .collectAsStateWithLifecycle(initialValue = emptyMap())

    // Section 1: Installed / Registered ACP Providers
    if (providers.isNotEmpty()) {
        AcpInstalledProvidersSection(
            providers = providers,
            catalogById = catalogById,
            installStates = installStates,
            runningSessionsByProvider = runningSessionsByProvider,
            executables = executables,
            preferences = preferences,
            backend = backend,
            checking = checking,
            onRunAction = ::runAction,
            onOpenDetail = { detailProviderId = it.id },
            onOpenAccount = { accountTarget = it },
            onEdit = { editing = it },
            onDelete = { deleting = it },
        )
    }

    // Section 3: Full Official ACP Registry (all supported agents, one-click download/install)
    AcpOfficialCatalogSection(
        catalog = catalog,
        providersByRegistryId = providersByRegistryId,
        installStates = installStates,
        registryLoaded = registryLoaded,
        registryAvailable = registryAvailable,
        checking = checking,
        isMusl = isMusl,
        hasNode = hasNode,
        hasUv = hasUv,
        onOpenAccount = { accountTarget = it },
        onDelete = { deleting = it },
    )

    val detailProvider = detailProviderId?.let { id -> providers.firstOrNull { it.id == id } }
    if (detailProvider != null) {
        val detailCatalog = detailProvider.registryId?.let { catalogById[it] }
        val detailRunning = runningSessionsByProvider[detailProvider.id] ?: 0
        val detailInstallState = installStates[detailProvider.registryId ?: detailProvider.id]
        AcpProviderDetailPage(
            provider = detailProvider,
            catalogEntry = detailCatalog,
            runningSessions = detailRunning,
            installState = detailInstallState,
            currentRuntime = currentRuntime,
            preferences = preferences,
            backend = backend,
            onBack = { detailProviderId = null },
            onOpenAccount = { accountTarget = it },
            onEdit = { editing = it },
            onDelete = { deleting = it },
        )
    }

    accountTarget?.let { target ->
        AcpAccountDialog(
            provider = target,
            backend = backend,
            onDismiss = { accountTarget = null },
            onConfigureEnv = {
                accountTarget = null
                editingExpandAdvanced = true
                editing = target
            },
        )
    }

    deleting?.let { provider ->
        AcpDeleteProviderDialog(
            provider = provider,
            onConfirm = {
                AcpAgentInstaller.uninstall(context, provider)
                deleting = null
            },
            onDismiss = { deleting = null },
        )
    }

    editing?.let { custom ->
        AcpEditProviderDialog(
            custom = custom,
            expandAdvanced = editingExpandAdvanced,
            onSave = { updated ->
                backend.saveRegistryProvider(updated) {
                    if (editing?.id == updated.id) { editing = null; editingExpandAdvanced = false }
                }
            },
            onDismiss = {
                editing = null
                editingExpandAdvanced = false
            },
        )
    }
}

@Composable
internal fun AcpInstallProgressBar(state: AcpInstallState?) {
    ComponentTransferProgress(
        label = state?.phase?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.claude_settings_screen_installing),
        downloaded = state?.downloadedBytes,
        total = state?.totalBytes,
        processingLabel = if (state?.extracting == true) stringResource(R.string.acp_install_extracting) else null,
    )
}

// Advanced AGY ACP startup permission setting.
@Composable
fun AgyAcpPermissionControl() {
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return
    val context = LocalContext.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpSessionFacade.get(context.applicationContext as Application) }
    val fullAccess by preferences.agyFullAccessState.collectAsStateWithLifecycle()
    val runningCounts by remember(backend) { backend.runningSessionCounts() }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val canChange = (runningCounts["agy"] ?: 0) == 0
    var confirmEnable by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun apply(value: Boolean) {
        if (!canChange) {
            error = context.getString(R.string.agclio_acp_detail_finish_tasks)
            return
        }
        error = null
        preferences.agyFullAccess = value
        backend.disconnectProvider("agy")
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.agclio_acp_detail_skip_approvals), style = AgclioDesign.typography.rowTitle)
                Text(stringResource(R.string.agclio_acp_detail_default_approvals), style = AgclioDesign.typography.rowSubtitle)
            }
            SettingsSwitch(
                checked = fullAccess,
                enabled = canChange,
                onCheckedChange = {
                    if (!canChange) error = context.getString(R.string.agclio_acp_detail_finish_tasks)
                    else if (it) confirmEnable = true else apply(false)
                },
            )
        }
        if (!canChange && error == null) Text(stringResource(R.string.agclio_acp_detail_finish_tasks), style = AgclioDesign.typography.rowSubtitle)
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    }
    if (confirmEnable) DsConfirmDialog(
        title = stringResource(R.string.agclio_acp_detail_skip_confirm),
        message = stringResource(R.string.agclio_acp_detail_skip_risk),
        confirmLabel = stringResource(R.string.agclio_acp_detail_enable), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = canChange,
        onDismiss = { confirmEnable = false },
        onConfirm = { confirmEnable = false; apply(true) }
    )
}


internal fun formatAcpCommandLine(command: List<String>): String =
    command.joinToString(" ") { arg ->
        val slash = '\\'
        val doubleQuote = '"'
        val singleQuote = '\''
        if (arg.isEmpty() || arg.any { it.isWhitespace() || it == doubleQuote || it == singleQuote || it == slash }) {
            buildString {
                append(doubleQuote)
                arg.forEach { ch ->
                    if (ch == slash || ch == doubleQuote) append(slash)
                    append(ch)
                }
                append(doubleQuote)
            }
        } else arg
    }

internal fun parseAcpCommandLine(input: String): List<String>? {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    val slash = '\\'
    val doubleQuote = '"'
    val singleQuote = '\''
    var quote: Char? = null
    var escape = false
    var tokenStarted = false
    fun finishToken() {
        if (tokenStarted) {
            result += current.toString()
            current.setLength(0)
            tokenStarted = false
        }
    }
    for (ch in input) {
        when {
            escape -> {
                current.append(ch)
                escape = false
            }
            ch == slash && quote != singleQuote -> {
                escape = true
                tokenStarted = true
            }
            quote != null -> {
                if (ch == quote) quote = null else current.append(ch)
            }
            ch == doubleQuote || ch == singleQuote -> {
                quote = ch
                tokenStarted = true
            }
            ch.isWhitespace() -> finishToken()
            else -> {
                current.append(ch)
                tokenStarted = true
            }
        }
    }
    if (quote != null || escape) return null
    finishToken()
    return result
}
