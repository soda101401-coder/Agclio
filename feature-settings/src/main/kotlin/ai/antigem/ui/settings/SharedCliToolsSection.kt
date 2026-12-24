package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.ui.dsh.DshInstallTransfer
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.local.SharedTools
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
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
    runtime: ai.antigem.data.local.RuntimeEnvironment,
    refreshRevision: Int,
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
    val revisions = cliJobs.mapValues { it.value.inventoryRevision }
    val environments by produceState<List<SharedTools.EnvironmentTarget>>(emptyList(), refreshTick, refreshRevision, runtime) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTools.installedEnvironments(context)
        }
    }
    val envStatuses by produceState<Map<String, List<SharedTools.EnvToolStatus>>?>(null, environments, runtime, refreshTick, refreshRevision, revisions, dshCompletion) {
        val inspected = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val ids=SharedTools.cliTools.map{it.id}.toSet()
            environments.associate { env -> env.id to SharedTools.inspectEnvironment(context,env).filter{it.toolId in ids} }
        }
        value = inspected
        // Only the selected environment needs live PATH/version fallback; known releases are immediate.
        var current = inspected[runtime.id].orEmpty()
        val missingIds = current.filter { !it.installed }.map { it.toolId }
        if (missingIds.isNotEmpty() && runtime.isInstalled && runtime.supportsStdio) {
            val liveFound = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { runtime.resolveExecutables(missingIds, runtime.homePath) }.getOrDefault(emptyMap())
            }
            if (liveFound.isNotEmpty()) {
                current = current.map { status ->
                    val foundPath = liveFound[status.toolId]
                    if (!status.installed && !foundPath.isNullOrBlank()) {
                        val probe=runCatching{runtime.executeArgv(listOf(foundPath,"--version"),timeoutSeconds=5)}.getOrNull()
                        status.copy(installed=true,path=foundPath,compatible=probe?.exitCode==0)
                    } else status
                }
                value = inspected + (runtime.id to current)
            }
        }
        if (current.any { it.installed && it.compatible && it.version == null }) {
            val resolved = current.map { SharedTools.readCliVersionForDisplay(runtime, it) }
            value = inspected + (runtime.id to resolved)
        }
    }
    val cliInventoryResult by produceState<Result<Map<String, SharedToolInventory>>?>(null, refreshTick, refreshRevision, revisions, dshCompletion) {
        value = null
        try {
            value = Result.success(SharedTools.cliInventories(context))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    val cliInventories = cliInventoryResult?.getOrNull().orEmpty()
    val currentStatuses = envStatuses?.get(runtime.id).orEmpty().associateBy { it.toolId }
    val jobBusy = cliJobs.values.any { it.running }
    var showImportSheet by remember { mutableStateOf(false) }
    var showCaptureSheet by remember { mutableStateOf(false) }
    var selectedTools by remember { mutableStateOf(setOf("agy", "codex")) }
    var selectedEnvs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var importBusy by remember { mutableStateOf(false) }
    var importFeedback by remember { mutableStateOf<List<SharedTools.ImportOutcome>>(emptyList()) }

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

    DsSectionHeader("Agent CLI · ${environments.firstOrNull { it.id == runtime.id }?.title ?: runtime.id}")
    cliInventoryResult?.exceptionOrNull()?.let {
        CliIssueSummary(resources.getString(R.string.agclio_shared_tool_ui_cli_read_failed), it.message)
    }

    DsSettingsGroup(SharedTools.cliTools.size, containerColor = cardBg) { index ->
        val tool = SharedTools.cliTools[index]
        val isDsh = tool.id == "dsh"
        val job = cliJobs[tool.id]
        val dshInstalling = isDsh && dshStatus.runtimeId == runtime.id && dshStatus.phase == DshLocalRuntime.Phase.INSTALLING
        val running = (job?.running == true) || dshInstalling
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
            envStatuses == null -> resources.getString(R.string.agclio_shared_tool_ui_reading)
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
            isDsh && !dshInstallError.isNullOrBlank() -> resources.getString(R.string.agclio_shared_tool_ui_install_failed)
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
        val mark = ai.antigem.ui.components.BrandMarks.forProvider(tool.id, tool.title)
        Column(Modifier.bringIntoViewRequester(rowLocations.getValue(tool.id))) {
            DsSettingsRow(
                title = tool.title,
                leading = {
                    if (mark != null) ai.antigem.ui.components.BrandLogo(mark, size = 24.dp)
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
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        DshLocalRuntime.install(context, forceUpdate = forceUpdate)
                                            .onFailure { err -> dshRequestError = err.message ?: resources.getString(R.string.agclio_shared_tool_ui_install_failed) }
                                    }
                                } else if (LocalCliJobs.start(context, tool.id, if (installed.installed) "update" else "install", runtime.identity) != null) {
                                    check.clear()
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
            } else if ((isDsh && !dshInstallError.isNullOrBlank()) || checkResult?.isFailure == true && !isChecking) {
                androidx.compose.foundation.layout.Box(modifier = statusModifier) {
                    CliIssueSummary(subtitle, dshInstallError?.takeIf { isDsh } ?: checkResult?.exceptionOrNull()?.message)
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
        DsSettingsGroup(2, containerColor = cardBg) { index ->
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
        ai.antigem.ui.designsystem.DsGroupedCard(containerColor = cardBg) {
            ComponentTransferProgress(
                label = stringResource(R.string.component_transfer_batch),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.md),
            )
        }
    }
    if (importFeedback.isNotEmpty()) {
        val failedCount = importFeedback.count { !it.success }
        val details = importFeedback.joinToString("\n") {
            val status = if (it.success) resources.getString(R.string.agclio_shared_tool_ui_success) else resources.getString(R.string.agclio_shared_tool_ui_failure)
            "[$status] [${it.environmentTitle}] ${it.toolId}: ${it.message}"
        }
        val text = if (failedCount in 1 until importFeedback.size) {
            stringResource(R.string.cli_import_partial_result, failedCount, importFeedback.size) + "\n" + details
        } else details
        DsHintBanner(
            text = text,
            tone = if (failedCount == 0) DsStatusTone.SUCCESS else DsStatusTone.WARNING,
        )
    }

    if (showImportSheet) {
        val tools = SharedTools.cliTools
        val toolIds = tools.map { it.id }.toSet()
        val envIds = environments.map { it.id }.toSet()
        val pickedTools = selectedTools.intersect(toolIds)
        val pickedEnvs = selectedEnvs.intersect(envIds)
        val canImport = pickedTools.isNotEmpty() && pickedEnvs.isNotEmpty() && !importBusy
        val allEnvState = when {
            pickedEnvs.isEmpty() -> ToggleableState.Off
            pickedEnvs.size == envIds.size -> ToggleableState.On
            else -> ToggleableState.Indeterminate
        }
        DsBottomSheet(onDismiss = { showImportSheet = false }, skipPartiallyExpanded = true) {
            Column(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.88f)
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
            ) {
                Text(
                    text = stringResource(R.string.cli_import_title),
                    modifier = Modifier.padding(bottom = AgclioDesign.spacing.md),
                    style = AgclioDesign.typography.pageTitle
                )
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(bottom = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsSectionHeader(stringResource(R.string.cli_import_tools))
                        DsSettingsGroup(tools.size, containerColor = cardBg) { index ->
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
                                onClick = {
                                    selectedTools = if (tool.id in pickedTools) pickedTools - tool.id else pickedTools + tool.id
                                }
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsSectionHeader(stringResource(R.string.cli_import_destinations))
                        DsSettingsGroup(environments.size + 1, containerColor = cardBg) { index ->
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
                    }
                }
                DsHairlineDivider()
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsSectionHeader(
                        title = stringResource(R.string.cli_import_summary, pickedTools.size, pickedEnvs.size),
                        subtitle = stringResource(R.string.cli_import_no_account)
                    )
                    DsButton(
                        text = stringResource(R.string.cli_import_start),
                        modifier = Modifier.fillMaxWidth(),
                        kind = DsButtonKind.PRIMARY,
                        enabled = canImport,
                        onClick = {
                            if (!canImport || importBusy) return@DsButton
                            showImportSheet = false
                            importBusy = true
                            importFeedback = emptyList()
                            scope.launch {
                                try {
                                    importFeedback = SharedTools.importCliBatch(context, pickedTools.toList(), pickedEnvs.toList())
                                    refreshTick++
                                } finally {
                                    importBusy = false
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    if (showCaptureSheet) {
        val candidates = environments.flatMap { env ->
            envStatuses?.get(env.id).orEmpty()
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
            if (candidates.isEmpty()) {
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
