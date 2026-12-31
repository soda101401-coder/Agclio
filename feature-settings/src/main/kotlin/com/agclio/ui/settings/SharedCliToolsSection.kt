package com.agclio.ui.settings

import com.agclio.data.preferences.AppBuildConfig
import com.agclio.core.resources.R
import com.agclio.data.local.DshLocalRuntime
import com.agclio.ui.dsh.DshInstallTransfer
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedTools
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCheckbox
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextLogPanel
import com.agclio.ui.designsystem.DsTopBarIconButton
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun CliRepositoryImportSection(
    cardBg: Color,
    runtime: com.agclio.data.local.RuntimeEnvironment,
    owner: SharedToolsRouteOwner,
    refreshRevision: Int,
    onInventoryChanged: () -> Unit,
) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val dshStatus by DshLocalRuntime.status.collectAsStateWithLifecycle()
    val dshProgress by DshLocalRuntime.installProgress.collectAsStateWithLifecycle()
    val dshCompletion = dshProgress?.takeIf { it.finished && it.runtimeId == runtime.id }
    var dshRequestError by remember(runtime.id, dshCompletion) { mutableStateOf<String?>(null) }
    val dshInstallError = dshRequestError ?: dshCompletion?.error
    var refreshTick by remember { mutableStateOf(0) }
    val environmentRead = sharedToolsRouteState(SharedToolsRouteProjection.environment, owner)
    val environment = environmentRead.snapshot?.value
    val environments = environment?.installed.orEmpty()
    val currentStatuses = environment?.selected.orEmpty().associateBy { it.toolId }
    val cliRead = sharedToolsRouteState(SharedToolsRouteProjection.cliInventory, owner)
    val cliInventoryResult = cliRead.snapshot?.value?.let { Result.success(it) }
        ?: cliRead.error?.let { Result.failure(it) }
    val cliInventories = cliRead.snapshot?.value.orEmpty()
    val jobBusy = cliJobs.values.any { it.running }
    var showImportSheet by remember { mutableStateOf(false) }
    var showCaptureSheet by remember { mutableStateOf(false) }
    var selectedTools by remember { mutableStateOf(setOf("agy", "codex")) }
    var selectedEnvs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var importBusy by remember { mutableStateOf(false) }
    var importFeedback by remember { mutableStateOf<List<SharedTools.ImportOutcome>>(emptyList()) }

    // Other installed environments are only inspected when the user opens Capture.
    val captureStatuses by produceState<Map<String, List<SharedTools.EnvToolStatus>>?>(
        null, showCaptureSheet, owner, environment, refreshTick,
    ) {
        if (!showCaptureSheet) return@produceState
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val ids = SharedTools.cliTools.map { it.id }.toSet()
            environments.mapNotNull { env ->
                try {
                    val statuses = if (env.id == runtime.id) environment?.selected.orEmpty()
                        else SharedTools.inspectEnvironment(context, env)
                    env.id to statuses.filter { it.toolId in ids }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }.toMap()
        }
    }

    val checks = SharedTools.cliTools.associate { tool ->
        val job = cliJobs[tool.id]
        val running = job?.running == true ||
            (tool.id == "dsh" && dshStatus.phase == DshLocalRuntime.Phase.INSTALLING)
        tool.id to rememberComponentUpdateCheck(
            runtime.identity to tool.id, currentStatuses[tool.id]?.version,
            Triple(job?.inventoryRevision, refreshTick, refreshRevision) to dshCompletion.takeIf { tool.id == "dsh" }, running,
        )
    }
    val availableUpdates = SharedTools.cliTools.mapNotNull { tool ->
        confirmedCliUpdate(tool, currentStatuses[tool.id], checks.getValue(tool.id).result?.getOrNull())
    }
    val anyChecking = checks.values.any { it.checking }
    val showOtherPanel = showImportSheet || showCaptureSheet || importBusy
    val lastShownByEnvironment = remember { mutableStateMapOf<String, Map<String, String>>() }
    var pendingNotice by remember(runtime.identity) { mutableStateOf(emptyList<CliUpdateNotice>()) }
    val rowLocations = remember { SharedTools.cliTools.associate { it.id to BringIntoViewRequester() } }
    LaunchedEffect(runtime.identity, availableUpdates, anyChecking, showOtherPanel) {
        if (anyChecking || showOtherPanel || RuntimeEnvironments.current(context).identity != runtime.identity)
            return@LaunchedEffect
        val previous = lastShownByEnvironment[runtime.id].orEmpty()
        val unseen = unseenCliUpdates(availableUpdates, previous)
        if (unseen.isNotEmpty()) {
            pendingNotice = (pendingNotice + unseen).associateBy { it.tool.id }.values.toList()
            lastShownByEnvironment[runtime.id] = previous + unseen.associate { it.tool.id to it.latest }
        }
    }
    val visibleUpdates = pendingNotice.filter { it in availableUpdates }
    if (!showOtherPanel && visibleUpdates.isNotEmpty()) {
        CliUpdatesAvailableSheet(
            updates = visibleUpdates,
            onDismiss = { pendingNotice = emptyList() },
            onReview = {
                pendingNotice = emptyList()
                val location = rowLocations.getValue(visibleUpdates.first().tool.id)
                scope.launch { location.bringIntoView() }
            },
        )
    }

    DsSectionHeader("Agent CLI · ${RuntimeEnvironments.independentDistro(runtime)?.title ?: runtime.id}")
    (cliRead.error ?: environmentRead.error)?.let {
        CliIssueSummary(resources.getString(R.string.agclio_shared_tool_ui_cli_read_failed), it.message)
    }

    DsSettingsGroup(SharedTools.cliTools.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        val tool = SharedTools.cliTools[index]
        val isDsh = tool.id == "dsh"
        val job = cliJobs[tool.id]
        var requestError by remember(runtime.identity, job?.id) { mutableStateOf<String?>(null) }
        val dshInstalling = isDsh && dshStatus.runtimeId == runtime.id && dshStatus.phase == DshLocalRuntime.Phase.INSTALLING
        val running = (job?.running == true) || dshInstalling
        val installError = if (isDsh) dshInstallError else requestError ?: cliJobFailure(job, runtime.id)
        val downloaded = job?.downloadedBytes
        val total = job?.totalBytes
        val extracting = job?.extracting == true
        val cliFraction = if (extracting) null else componentTransferFraction(downloaded, total)
        val installed = currentStatuses[tool.id]
        val check = checks.getValue(tool.id)
        val checkResult = check.result
        val latest = checkResult?.getOrNull()
        val comparison = latest?.let { version ->
            installed?.version?.let { if (version == it) 0 else SharedTools.compareCliVersions(version, it) }
        }
        val hasUpdate = latest != null && (comparison == null || comparison > 0)
        val isChecking = check.checking
        val installedLabel = when {
            installed?.installed == true -> installed.version ?: resources.getString(R.string.agclio_shared_tool_ui_version_unknown)
            environment == null -> resources.getString(R.string.agclio_shared_tool_ui_reading)
            installed == null -> resources.getString(R.string.agclio_shared_tool_ui_environment_not_ready)
            else -> resources.getString(R.string.agclio_shared_tool_ui_not_installed)
        }
        val subtitle = when {
            running && extracting -> resources.getString(R.string.agclio_shared_tool_ui_verifying_extracting)
            running && cliFraction != null && downloaded != null && total != null ->
                resources.getString(R.string.agclio_shared_tool_ui_download_fraction, (cliFraction * 100).toInt(), Formatter.formatFileSize(context, downloaded), Formatter.formatFileSize(context, total))
            running && downloaded != null ->
                resources.getString(R.string.agclio_shared_tool_ui_downloaded, Formatter.formatFileSize(context, downloaded))
            dshInstalling -> resources.getString(R.string.agclio_shared_tool_ui_installing)
            running -> if (job?.kind == "install") resources.getString(R.string.agclio_shared_tool_ui_installing) else resources.getString(R.string.agclio_shared_tool_ui_updating)
            !installError.isNullOrBlank() -> resources.getString(R.string.agclio_shared_tool_ui_install_failed)
            installed?.installed == true && !installed.compatible -> resources.getString(R.string.agclio_shared_tool_ui_version_incompatible, installedLabel)
            isChecking -> resources.getString(R.string.agclio_shared_tool_ui_checking_version, installedLabel)
            checkResult?.isFailure == true -> installedLabel + " · " + resources.getString(R.string.cli_panel_check_failed)
            comparison == null && latest != null -> stringResource(R.string.agclio_component_version_unknown, latest)
            hasUpdate -> "$installedLabel → $latest"
            comparison == 0 -> resources.getString(R.string.agclio_shared_tool_ui_latest_version, installedLabel)
            comparison != null && comparison < 0 -> resources.getString(R.string.agclio_shared_tool_ui_newer_version, installedLabel)
            else -> installedLabel
        }
        val actionLabel = when {
            running -> resources.getString(R.string.agclio_shared_tool_ui_working)
            installed == null -> resources.getString(R.string.agclio_shared_tool_ui_reading)
            !installed.installed -> resources.getString(R.string.agclio_shared_tool_ui_install)
            !installed.compatible -> resources.getString(R.string.agclio_shared_tool_ui_reinstall)
            hasUpdate -> resources.getString(R.string.agclio_shared_tool_ui_update)
            else -> resources.getString(R.string.agclio_shared_tool_ui_check_updates)
        }
        val mark = com.agclio.ui.components.BrandMarks.forProvider(tool.id, tool.title)
        Column(Modifier.bringIntoViewRequester(rowLocations.getValue(tool.id))) {
            DsSettingsRow(
                title = tool.title,
                leading = {
                    if (mark != null) com.agclio.ui.components.BrandLogo(mark, size = 24.dp)
                    else androidx.compose.material3.Icon(DsRoundedIcons.Terminal, contentDescription = null,
                        modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                },
                trailing = {
                    DsButton(
                        text = actionLabel,
                        kind = when {
                            running -> DsButtonKind.SECONDARY
                            hasUpdate || installed?.installed == false -> DsButtonKind.PRIMARY
                            else -> DsButtonKind.TEXT
                        },
                        size = DsButtonSize.COMPACT,
                        minHeight = 34.dp,
                        loading = isChecking,
                        enabled = installed != null && runtime.isInstalled &&
                            (isDsh || LocalCliJobs.available(context)) &&
                            !jobBusy && !dshInstalling && !isChecking,
                        onClick = {
                            if (installed == null || RuntimeEnvironments.current(context).identity != runtime.identity)
                                return@DsButton
                            if (!installed.installed || !installed.compatible || hasUpdate) {
                                if (isDsh) {
                                    dshRequestError = null
                                    check.clear()
                                    val forceUpdate = installed.installed
                                    val origin = runtime.identity
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        DshLocalRuntime.install(context, forceUpdate = forceUpdate, origin = origin)
                                            .onFailure { err -> dshRequestError = err.message ?: resources.getString(R.string.agclio_shared_tool_ui_install_failed) }
                                    }
                                } else {
                                    requestError = null
                                    if (LocalCliJobs.start(context, tool.id, if (installed.installed) "update" else "install", runtime.identity) != null) {
                                        check.clear()
                                    } else requestError = resources.getString(R.string.agclio_shared_tool_ui_install_failed)
                                }
                            } else {
                                check.start(scope) { SharedTools.latestCliVersion(context, tool.id, runtime.id) }
                            }
                        }
                    )
                },
            )
            val statusModifier = Modifier.fillMaxWidth()
                .padding(horizontal = SettingsDesign.PageGutter)
                .padding(bottom = AgclioDesign.spacing.sm)
            if (dshInstalling) {
                DshInstallTransfer(dshStatus, modifier = statusModifier)
            } else if (running) {
                ComponentTransferProgress(
                    label = subtitle,
                    modifier = statusModifier,
                    downloaded = downloaded,
                    total = total,
                    processingLabel = if (extracting) stringResource(R.string.component_transfer_unpacking) else null
                )
            } else if (!installError.isNullOrBlank() || checkResult?.isFailure == true && !isChecking) {
                androidx.compose.foundation.layout.Box(modifier = statusModifier) {
                    CliIssueSummary(subtitle, installError ?: checkResult?.exceptionOrNull()?.message)
                }
            } else {
                Text(
                    text = subtitle,
                    modifier = statusModifier,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (environments.size > 1) {
        DsSettingsGroup(2, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = stringResource(R.string.cli_import_title),
                    subtitle = stringResource(R.string.cli_import_entry_detail),
                    icon = DsRoundedIcons.Download,
                    onClick = {
                        selectedEnvs = environments.map { it.id }.toSet()
                        showImportSheet = true
                    },
                    enabled = !importBusy,
                    showChevron = true
                )
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.cli_import_capture_title),
                    subtitle = stringResource(R.string.cli_import_capture_detail),
                    icon = DsRoundedIcons.Terminal,
                    onClick = { showCaptureSheet = true },
                    enabled = !importBusy,
                    showChevron = true
                )
            }
        }
    }

    if (importBusy) {
        com.agclio.ui.designsystem.DsGroupedCard(containerColor = cardBg) {
            ComponentTransferProgress(
                label = stringResource(R.string.component_transfer_batch),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.md),
            )
        }
    }
    if (importFeedback.isNotEmpty()) {
        var showImportDetails by remember(importFeedback) { mutableStateOf(false) }
        val failedCount = importFeedback.count { !it.success }
        val title = stringResource(R.string.cli_import_title)
        val summary = when (failedCount) {
            0 -> stringResource(R.string.agclio_shared_tool_ui_success)
            importFeedback.size -> stringResource(R.string.agclio_shared_tool_ui_failure)
            else -> stringResource(R.string.cli_import_partial_result, failedCount, importFeedback.size)
        }
        val allowDetails = failedCount > 0 || AppBuildConfig.isDebug
        DsHintBanner(
            text = "$title · $summary",
            tone = if (failedCount == 0) DsStatusTone.SUCCESS else DsStatusTone.WARNING,
            actionLabel = if (allowDetails) stringResource(R.string.cli_panel_details) else null,
            onAction = if (allowDetails) ({ showImportDetails = true }) else null
        )
        if (allowDetails && showImportDetails) {
            val details = importFeedback.joinToString("\n") {
                val status = if (it.success) resources.getString(R.string.agclio_shared_tool_ui_success)
                    else resources.getString(R.string.agclio_shared_tool_ui_failure)
                "[$status] [${it.environmentTitle}] ${it.toolId}: ${it.message}"
            }
            SettingsSheet(title = title, onDismiss = { showImportDetails = false }) {
                DsTextLogPanel(text = details)
            }
        }
    }

    if (showImportSheet) {
        val tools = SharedTools.cliTools
        val toolIds = cachedCliToolIds(cliInventories)
        val envIds = environments.map { it.id }.toSet()
        val pickedTools = selectedTools.intersect(toolIds)
        val pickedEnvs = selectedEnvs.intersect(envIds)
        val canImport = pickedTools.isNotEmpty() && pickedEnvs.isNotEmpty() && !importBusy
        val allEnvState = when {
            pickedEnvs.isEmpty() -> ToggleableState.Off
            pickedEnvs.size == envIds.size -> ToggleableState.On
            else -> ToggleableState.Indeterminate
        }
        SettingsSheet(
            title = stringResource(R.string.cli_import_title),
            onDismiss = { showImportSheet = false },
            leading = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_cancel),
                    onClick = { showImportSheet = false }
                )
            },
            headerActions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.cli_import_start),
                    enabled = canImport,
                    onClick = {
                        if (canImport && !importBusy) {
                            showImportSheet = false
                            importBusy = true
                            importFeedback = emptyList()
                            scope.launch {
                                try {
                                    importFeedback = SharedTools.importCliBatch(context, pickedTools.toList(), pickedEnvs.toList())
                                    refreshTick++
                                    onInventoryChanged()
                                } finally {
                                    importBusy = false
                                }
                            }
                        }
                    }
                )
            }
        ) {
            DsSectionHeader(title = stringResource(R.string.cli_import_tools))
            DsSettingsGroup(tools.size) { index ->
                val tool = tools[index]
                val cached = cliInventories[tool.id]?.releases?.firstOrNull()?.version
                val status = when {
                    cliInventoryResult == null -> stringResource(R.string.cli_import_checking)
                    cliInventoryResult?.isFailure == true -> stringResource(R.string.cli_import_cache_unknown)
                    else -> cached ?: stringResource(R.string.cli_import_needs_download)
                }
                CliImportChoiceRow(
                    title = tool.title,
                    subtitle = status,
                    state = ToggleableState(tool.id in pickedTools),
                    enabled = tool.id in toolIds,
                    onClick = {
                        selectedTools = if (tool.id in pickedTools) pickedTools - tool.id else pickedTools + tool.id
                    }
                )
            }
            DsSectionHeader(title = stringResource(R.string.cli_import_destinations))
            DsSettingsGroup(environments.size + 1) { index ->
                if (index == 0) {
                    CliImportChoiceRow(
                        title = stringResource(R.string.cli_import_select_all),
                        enabled = envIds.isNotEmpty(),
                        state = allEnvState,
                        onClick = { selectedEnvs = if (allEnvState == ToggleableState.On) emptySet() else envIds }
                    )
                } else {
                    val env = environments[index - 1]
                    CliImportChoiceRow(
                        title = env.title,
                        subtitle = env.libc.name.lowercase(),
                        state = ToggleableState(env.id in pickedEnvs),
                        onClick = {
                            selectedEnvs = if (env.id in pickedEnvs) pickedEnvs - env.id else pickedEnvs + env.id
                        }
                    )
                }
            }
            DsSectionFooter(stringResource(R.string.cli_import_summary, pickedTools.size, pickedEnvs.size))
            DsSectionFooter(stringResource(R.string.cli_import_no_account))
        }
    }

    if (showCaptureSheet) {
        val candidates = environments.flatMap { env ->
            captureStatuses?.get(env.id).orEmpty()
                .filter { it.installed && it.compatible }
                .map { item -> env to item }
        }
        SettingsSubPage(
            title = stringResource(R.string.cli_import_capture_title),
            onBack = { showCaptureSheet = false }
        ) {
            Text(
                stringResource(R.string.cli_import_capture_detail),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (captureStatuses == null) {
                DsEmptyState(icon = DsRoundedIcons.Download, title = stringResource(R.string.cli_import_checking))
            } else if (candidates.isEmpty()) {
                DsEmptyState(icon = DsRoundedIcons.Download, title = stringResource(R.string.cli_import_capture_empty))
            } else {
                DsGroupedCard {
                    Column(Modifier.fillMaxWidth()) {
                        candidates.forEach { (env, item) ->
                            DsActionItem(
                                text = {
                                    Column {
                                        Text("${env.title} · ${item.toolId}")
                                        Text(item.path.orEmpty(), style = AgclioDesign.typography.rowSubtitle)
                                    }
                                },
                                onClick = {
                                    showCaptureSheet = false
                                    importBusy = true
                                    scope.launch {
                                        try {
                                            importFeedback = listOf(
                                                SharedTools.importCliFromEnvironmentToStore(context, item.toolId, env)
                                            )
                                            refreshTick++
                                            onInventoryChanged()
                                        } finally {
                                            importBusy = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Optional offline reuse has no network installation phase. */
internal fun cachedCliToolIds(inventory: Map<String, com.agclio.data.local.SharedToolInventory>): Set<String> =
    inventory.filterValues { it.releases.isNotEmpty() }.keys

/** Native operation receipts are scoped to the selected environment. */
internal fun cliJobFailure(job: LocalCliJobs.JobState?, runtimeId: String): String? =
    job?.takeIf { it.runtimeId == runtimeId && !it.running && it.exitCode != null && it.exitCode != 0 }
        ?.let { it.log.takeIf(String::isNotBlank) ?: "exit ${it.exitCode}" }

/** The row is the single accessible checkbox target. */
@Composable
private fun CliImportChoiceRow(
    title: String,
    state: ToggleableState,
    onClick: () -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    DsSettingsRow(
        title = title,
        subtitle = subtitle,
        modifier = Modifier.semantics {
            role = Role.Checkbox
            toggleableState = state
        },
        enabled = enabled,
        trailing = {
            if (state == ToggleableState.Indeterminate) {
                Icon(
                    DsRoundedIcons.Remove,
                    contentDescription = null,
                    modifier = Modifier.size(AgclioDesign.iconSizes.md),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                DsCheckbox(checked = state == ToggleableState.On, onCheckedChange = null, enabled = enabled)
            }
        },
        onClick = onClick
    )
}
