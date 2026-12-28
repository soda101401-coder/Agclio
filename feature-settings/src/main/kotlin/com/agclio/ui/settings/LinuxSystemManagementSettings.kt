@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsGroupedCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import com.agclio.core.resources.R
import com.agclio.data.local.*
import com.agclio.data.files.ExplorerNav
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsIconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import com.agclio.ui.designsystem.*
import android.text.format.Formatter
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date
import com.agclio.ui.designsystem.DsExpandableContent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp

private enum class SystemSection(val label: Int) {
    OVERVIEW(R.string.linux_system_overview), PACKAGES(R.string.linux_system_packages),
    PROCESSES(R.string.linux_system_processes), STORAGE(R.string.linux_system_storage),
    PATHS(R.string.linux_system_paths)
}
private typealias PackageConfirmation = LinuxSystemManagement.PackagePlan

@Composable
internal fun LinuxSystemManagementSettings(cardBg: Color, distro: LinuxTerminalRuntime,
    policy: LinuxExecPolicy?, enabled: Boolean, onOpenTerminal: () -> Unit,
    onOpenFiles: () -> Unit, onOpenNetwork: () -> Unit) {
    var section by remember(distro) { mutableStateOf<SystemSection?>(null) }
    DsSettingsGroup(SystemSection.entries.size + 1, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        if (index == SystemSection.entries.size) {
            DsSettingsRow(title = stringResource(R.string.linux_dns_title), icon = DsRoundedIcons.Ethernet,
                enabled = enabled, onClick = onOpenNetwork)
        } else {
            val item = SystemSection.entries[index]
            val icon = when (item) {
                SystemSection.OVERVIEW -> DsRoundedIcons.About
                SystemSection.PACKAGES -> DsRoundedIcons.Extensions
                SystemSection.PROCESSES -> DsRoundedIcons.Usage
                SystemSection.STORAGE -> DsRoundedIcons.Archive
                SystemSection.PATHS -> DsRoundedIcons.Folder
            }
            DsSettingsRow(title = stringResource(item.label), icon = icon,
                enabled = enabled && policy != null, onClick = { section = item })
        }
    }
    val item = section
    if (item != null && policy != null) {
        SettingsSubPage(title = distro.title + " · " + stringResource(item.label), onBack = { section = null }) {
            LinuxSystemSection(cardBg, distro, policy, item, onOpenFiles) {
                section = null
                onOpenTerminal()
            }
        }
    }
}

@Composable
private fun LinuxSystemSection(cardBg: Color, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    section: SystemSection, onOpenFiles: () -> Unit, onOpenTerminal: () -> Unit) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var work by remember { mutableStateOf<Job?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<LinuxSystemManagement.Observation?>(null) }
    var ports by remember { mutableStateOf<LinuxSystemManagement.PortReport?>(null) }
    var currentQuery by remember { mutableStateOf<LinuxSystemManagement.Query?>(null) }
    var overview by remember { mutableStateOf<LinuxSystemManagement.Overview?>(null) }
    var storage by remember { mutableStateOf<LinuxSystemStorage.Report?>(null) }
    var term by remember { mutableStateOf("") }
    var selectedPath by remember { mutableStateOf<String?>(null) }
    var selectedPackageJob by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<PackageConfirmation?>(null) }
    var reviewingPackagePreview by remember { mutableStateOf(false) }
    var requested by remember { mutableStateOf<String?>(null) }
    val snapshot by RuntimeHostClient.snapshot.collectAsStateWithLifecycle()
    val connected by RuntimeHostClient.connected.collectAsStateWithLifecycle()
    var local by remember { mutableStateOf<List<RuntimeExecutionStatus>>(emptyList()) }
    val tabs by LocalTerminalManager.sessions.collectAsStateWithLifecycle()
    val busy = work != null
    val packageJobs = snapshot?.sessions.orEmpty().filter { it.environment == distro.container && it.packageAction != null }
    val activePackage = packageJobs.any { it.phase.active && connected }

    fun perform(block: suspend () -> Unit) {
        if (work != null) return
        error = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: failure.javaClass.simpleName }
            finally { work = null; submitting = false }
        }
        work = job
        job.start()
    }
    fun query(query: LinuxSystemManagement.Query, value: String = "") = perform {
        result = null
        currentQuery = query
        result = LinuxSystemManagement.packages(context, distro, policy, query, value)
    }
    fun plan(action: LinuxSystemManagement.Action, value: String = "") = perform {
        val prepared = LinuxSystemManagement.preparePackage(context, distro, policy, action, value)
        val preview = prepared.preview
        if (preview != null && preview.exitCode != 0) {
            currentQuery = null
            result = preview
            error = resources.getString(R.string.agclio_linux_panel_package_simulation_failed)
        } else {
            reviewingPackagePreview = !preview?.output.isNullOrBlank()
            confirmation = prepared
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, section) {
        when (section) {
            SystemSection.OVERVIEW -> perform { overview = LinuxSystemManagement.overview(context, distro, policy) }
            SystemSection.PACKAGES -> {
                try { withContext(Dispatchers.IO) { RuntimeHostClient.connect(context) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message }
                query(LinuxSystemManagement.Query.INSTALLED)
            }
            SystemSection.STORAGE -> {
                perform { storage = LinuxSystemStorage.scan(context, distro) }
                if (LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT) {
                    try { withContext(Dispatchers.IO) { RuntimeHostClient.connect(context) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message }
                }
            }
            SystemSection.PROCESSES -> {
                try { withContext(Dispatchers.IO) { RuntimeHostClient.connect(context) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message }
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        local = withContext(Dispatchers.IO) { RuntimeExecutions.snapshot().filter { it.runtimeId == "app:linux:" + distro.container } }
                        delay(1000)
                    }
                }
            }
            SystemSection.PATHS -> Unit
        }
    }
    LaunchedEffect(requested, snapshot?.sessions?.any { it.requestId == requested }) {
        val id = requested ?: return@LaunchedEffect
        if (snapshot?.sessions?.any { it.requestId == id } != true) {
            delay(10_000)
            if (snapshot?.sessions?.any { it.requestId == id } != true) {
                error = resources.getString(R.string.agclio_linux_panel_package_unconfirmed, id)
                return@LaunchedEffect
            }
        }
        snapshot?.sessions?.firstOrNull { it.requestId == id }?.let { task ->
            if (task.packageAction == null) error = task.detail ?: resources.getString(R.string.agclio_linux_panel_package_rejected)
        }
        requested = null
    }

    val actions = mutableListOf<Triple<String, Boolean, () -> Unit>>()
    val packageQueries = mutableListOf<Triple<String, Boolean, () -> Unit>>()
    fun action(label: String, available: Boolean = !busy, click: () -> Unit) { actions.add(Triple(label, available, click)) }
    when (section) {
        SystemSection.OVERVIEW -> {
            overview?.let { info ->
                Text(stringResource(R.string.agclio_linux_panel_image_source, info.image ?: stringResource(R.string.agclio_linux_panel_unknown), info.source ?: stringResource(R.string.agclio_linux_panel_unknown)),
                    style = AgclioDesign.typography.rowSubtitle)
                Text(stringResource(R.string.agclio_linux_panel_executor, info.executor ?: stringResource(R.string.agclio_linux_panel_unknown), info.mode ?: stringResource(R.string.agclio_linux_panel_unknown)) +
                    "\n" + info.executorDetail, style = AgclioDesign.typography.rowSubtitle)
                Text(stringResource(R.string.agclio_linux_panel_executor_version, info.executorVersion ?: stringResource(R.string.agclio_linux_panel_unknown)), style = AgclioDesign.typography.rowSubtitle)
                if (info.artifacts.isNotEmpty()) LogBox(info.artifacts)
                Text(stringResource(R.string.linux_system_host_info, info.hostKernel ?: stringResource(R.string.agclio_linux_panel_unknown),
                    info.hostPageSize?.toString() ?: stringResource(R.string.agclio_linux_panel_unknown), info.hostAbi ?: stringResource(R.string.agclio_linux_panel_unknown)), style = AgclioDesign.typography.rowSubtitle)
                Text(stringResource(R.string.linux_system_host_sdk, info.hostApi?.toString() ?: stringResource(R.string.agclio_linux_panel_unknown),
                    info.targetSdk?.toString() ?: stringResource(R.string.agclio_linux_panel_unknown)), style = AgclioDesign.typography.rowSubtitle)
                LogBox(info.guest.output.ifBlank { stringResource(R.string.agclio_linux_panel_exit_code, info.guest.exitCode) }.lines())
            }
        }
        SystemSection.PACKAGES -> {
            val apt = LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT
            if (apt) DsTextField(value = term, onValueChange = { term = it.take(128) },
                label = stringResource(R.string.linux_system_package_name), singleLine = true,
                    placeholder = stringResource(R.string.agclio_linux_panel_package_hint))
            LinuxSystemManagement.Query.entries.filter { LinuxSystemManagement.supports(distro, it) }.forEach { q ->
                val needsTerm = q in setOf(LinuxSystemManagement.Query.SEARCH, LinuxSystemManagement.Query.DETAIL)
                packageQueries.add(Triple(queryLabel(q), !busy && (!needsTerm || term.isNotBlank())) {
                    query(q, if (needsTerm) term.trim() else "")
                })
            }
            if (apt) LinuxSystemManagement.Action.entries.filterNot { it == LinuxSystemManagement.Action.CLEAN_CACHE }.forEach { a ->
                val needsTerm = a in setOf(LinuxSystemManagement.Action.INSTALL, LinuxSystemManagement.Action.REMOVE, LinuxSystemManagement.Action.UPGRADE_ONE)
                action(actionLabel(a), !busy && !activePackage && requested == null && (!needsTerm || term.isNotBlank())) {
                    plan(a, if (needsTerm) term.trim() else "")
                }
            } else Text(stringResource(R.string.linux_system_package_terminal_only), style = AgclioDesign.typography.rowSubtitle)
            if (!apt) action(stringResource(R.string.linux_independent_open)) {
                LocalTerminalManager.openStandaloneLinuxTerminal(context, distro, policy); onOpenTerminal()
            }
            requested?.let { Text(stringResource(R.string.runtime_host_pending, it), style = AgclioDesign.typography.rowSubtitle) }
            val jobs = packageJobs.sortedByDescending { it.startedAt }.take(8)
            if (jobs.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.linux_settings_package_history))
                DsSettingsGroup(jobs.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                    val task = jobs[index]
                    val isExpanded = selectedPackageJob == task.requestId
                    Column(Modifier.fillMaxWidth()) {
                        DsSettingsRow(
                            title = listOfNotNull(task.packageAction, task.packageName?.takeIf { it.isNotBlank() }).joinToString(" "),
                            subtitle = (if (!connected && task.phase.active) stringResource(R.string.agclio_linux_panel_state_unknown) else linuxPhaseLabel(task.phase.name)) +
                                " · " + DateFormat.getDateTimeInstance().format(Date(task.startedAt)),
                            icon = DsRoundedIcons.History, expanded = isExpanded,
                            onClick = { selectedPackageJob = if (isExpanded) null else task.requestId }
                        )
                        DsExpandableContent(expanded = isExpanded) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                Text(linuxPhaseLabel(task.phase.name) +
                                    (task.exitCode?.let { " · " + stringResource(R.string.agclio_linux_panel_exit_code, it) } ?: ""), style = AgclioDesign.typography.rowSubtitle)
                                task.detail?.let { Hint(it) }
                                if (task.outputTail.isNotBlank()) LogBox(task.outputTail.lines())
                            }
                        }
                    }
                }
            }
        }
        SystemSection.PROCESSES -> {
            var showAllPorts by remember(distro) { mutableStateOf(false) }
            action(stringResource(R.string.linux_system_guest_ps)) { perform { ports = null; currentQuery = null; result = LinuxSystemManagement.processes(context, distro, policy) } }
            action(stringResource(R.string.linux_system_ports)) { perform { result = null; currentQuery = null; showAllPorts = false; ports = LinuxSystemManagement.ports(context, distro, policy) } }
            ports?.let { report ->
                DsSectionHeader(
                    title = stringResource(R.string.linux_system_ports),
                    subtitle = DateFormat.getDateTimeInstance().format(Date(report.observedAt))
                )
                if (!report.complete) DsHintBanner(text = stringResource(R.string.agclio_linux_panel_ports_partial), tone = DsStatusTone.WARNING)
                if (report.sockets.isEmpty()) {
                    DsSectionFooter(stringResource(R.string.agclio_linux_panel_ports_empty))
                } else {
                    val maxSockets = report.sockets.take(150)
                    val visibleSockets = if (showAllPorts) maxSockets else maxSockets.take(8)
                    DsGroupedCard(containerColor = cardBg) {
                        visibleSockets.forEachIndexed { idx, socket ->
                            if (idx > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            DsSettingsRow(
                                title = socket.protocol.uppercase() + " · " + (socket.family ?: stringResource(R.string.agclio_linux_panel_unknown)) + " · " + socket.address + ":" + socket.port,
                                subtitle = linuxBindingLabel(socket.binding) + " · " + (socket.ownerObservation ?: stringResource(R.string.agclio_linux_panel_port_owner_unknown))
                            )
                        }
                        if (maxSockets.size > 8) {
                            DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            DsButton(
                                text = if (showAllPorts) stringResource(R.string.agclio_status_collapse) else stringResource(R.string.agclio_execution_show_more_records, maxSockets.size - 8),
                                onClick = { showAllPorts = !showAllPorts },
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xs)
                            )
                        }
                    }
                }
                if (report.sockets.size > 150) DsSectionFooter(stringResource(R.string.agclio_linux_panel_port_limit, report.sockets.size))
                if (report.diagnostics.isNotBlank()) DsSectionFooter(report.diagnostics)
            }
            val distroSessions = snapshot?.sessions.orEmpty().filter { it.environment == distro.container }.take(24)
            val distroTabs = tabs.filter { tab -> tab.runtime?.let { RuntimeEnvironments.independentDistro(it) } == distro && !tab.serviceOwned }
            val localSlice = local.take(24)
            if (localSlice.isNotEmpty() || distroSessions.isNotEmpty() || distroTabs.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.runtime_local_executions_title))
                DsGroupedCard(containerColor = cardBg) {
                    var rowCount = 0
                    localSlice.forEach { entry ->
                        if (rowCount++ > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        val title = listOfNotNull(linuxRoleLabel(entry.owner.role.name), entry.owner.agent?.name).joinToString(" · ")
                        val sub = listOfNotNull(
                            linuxPhaseLabel(entry.phase.name),
                            entry.exitCode?.let { stringResource(R.string.agclio_linux_panel_exit_code_short, it) }
                        ).joinToString(" · ")
                        DsSettingsRow(title = title, subtitle = sub)
                    }
                    distroSessions.forEach { entry ->
                        if (rowCount++ > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        val kindLabel = when (entry.kind.name.uppercase()) {
                            "COMMAND" -> stringResource(R.string.agclio_linux_panel_background_command)
                            "PTY" -> stringResource(R.string.agclio_linux_panel_persistent_terminal)
                            else -> entry.kind.name
                        }
                        val phaseText = if (!connected && entry.phase.active) stringResource(R.string.agclio_linux_panel_state_unknown) else linuxPhaseLabel(entry.phase.name)
                        DsSettingsRow(
                            title = kindLabel,
                            subtitle = "$phaseText · ${DateFormat.getDateTimeInstance().format(Date(entry.startedAt))}"
                        )
                    }
                    distroTabs.forEach { tab ->
                        if (rowCount++ > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        val exited by tab.isExited.collectAsStateWithLifecycle()
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_linux_panel_terminal_label, stringResource(if (exited) R.string.agclio_linux_panel_terminal_exited else R.string.agclio_linux_panel_phase_running))
                        )
                    }
                }
            }
        }
        SystemSection.STORAGE -> {
            action(stringResource(R.string.runtime_host_refresh)) { perform { storage = LinuxSystemStorage.scan(context, distro) } }
            if (LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT)
                action(actionLabel(LinuxSystemManagement.Action.CLEAN_CACHE), !busy && !activePackage && requested == null) {
                    plan(LinuxSystemManagement.Action.CLEAN_CACHE)
                }
            storage?.let { report ->
                if (!report.complete) {
                    val summary = stringResource(R.string.linux_system_storage_partial)
                    DsHintBanner(text = (listOf(summary) + report.warnings).joinToString("\n"), tone = DsStatusTone.WARNING)
                }
                if (report.usage.isNotEmpty()) {
                    DsGroupedCard(containerColor = cardBg) {
                        report.usage.entries.forEachIndexed { idx, (category, usage) ->
                            if (idx > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            DsSettingsRow(
                                title = storageLabel(category),
                                subtitle = stringResource(R.string.linux_system_storage_usage,
                                    Formatter.formatFileSize(context, usage.logicalBytes), Formatter.formatFileSize(context, usage.allocatedBytes))
                            )
                        }
                    }
                }
                DsSectionFooter(
                    listOf(
                        stringResource(R.string.linux_system_storage_boundary),
                        stringResource(R.string.linux_system_available, Formatter.formatFileSize(context, report.availableBytes)),
                        DateFormat.getDateTimeInstance().format(Date(report.scannedAt))
                    ).joinToString("\n")
                )
            }
        }
        SystemSection.PATHS -> {
            val paths = LinuxSystemManagement.systemPaths(distro)
            if (paths.isNotEmpty()) DsSettingsGroup(paths.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                val path = paths[index]
                Box {
                    DsSettingsRow(
                        title = path,
                        icon = DsRoundedIcons.Folder,
                        enabled = !busy,
                        trailing = {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = path,
                                enabled = !busy,
                                onClick = { selectedPath = path },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = { selectedPath = path }
                    )
                    DsAnchoredPopup(
                        expanded = selectedPath == path,
                        onDismissRequest = { if (selectedPath == path) selectedPath = null },
                        fitContent = true
                    ) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.linux_settings_open_files)) },
                            leadingIcon = { Icon(DsRoundedIcons.Folder, null) },
                            onClick = {
                                selectedPath = null
                                perform {
                                    val scoped = withContext(Dispatchers.IO) { RustPublicServices.systemExplorerPath(context, distro, path) }
                                    ExplorerNav.open("screen", scoped)
                                    onOpenFiles()
                                }
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.linux_independent_open)) },
                            leadingIcon = { Icon(DsRoundedIcons.Terminal, null) },
                            onClick = {
                                selectedPath = null
                                LocalTerminalManager.openLinuxSystemDirectory(context, distro, policy, path)
                                onOpenTerminal()
                            }
                        )
                    }
                }
            }
            SettingsSectionFooter(stringResource(R.string.linux_system_paths_boundary))
        }
    }
    if (busy) {
        DsLoadingRow(stringResource(R.string.linux_system_reading))
        if (!submitting) action(stringResource(R.string.linux_maintenance_cancel), true) { work?.cancel() }
    }
    if (packageQueries.isNotEmpty()) {
        DsSectionHeader(stringResource(R.string.linux_guide_package_queries))
        DsSettingsGroup(packageQueries.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            val item = packageQueries[index]
            DsSettingsRow(title = item.first, icon = DsRoundedIcons.Search, enabled = item.second, onClick = item.third)
        }
    }
    if (actions.isNotEmpty()) {
        if (section == SystemSection.PACKAGES) DsSectionHeader(stringResource(R.string.linux_guide_package_actions))
        DsSettingsGroup(actions.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            val item = actions[index]
            val destructive = section == SystemSection.PACKAGES && item.first == stringResource(R.string.linux_system_remove)
            DsSettingsRow(title = item.first,
                icon = if (destructive) DsRoundedIcons.Delete else DsRoundedIcons.Settings,
                destructive = destructive, enabled = item.second, onClick = item.third)
        }
    }
    when (section) {
        SystemSection.PACKAGES -> SettingsSectionFooter(stringResource(R.string.linux_system_package_boundary))
        SystemSection.PROCESSES -> SettingsSectionFooter(stringResource(R.string.linux_system_observation_boundary))
        else -> Unit
    }
    result?.let { observed ->
        Text("exit=" + observed.exitCode, style = AgclioDesign.typography.rowSubtitle)
        if (currentQuery == LinuxSystemManagement.Query.INSTALLED && LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT && observed.exitCode == 0) {
            val entries = LinuxSystemManagement.parseInstalled(observed.output)
            val visible = entries.filter { term.isBlank() || it.name.contains(term, ignoreCase = true) }
            Text(stringResource(R.string.linux_system_list_count, visible.size, entries.size), style = AgclioDesign.typography.rowSubtitle)
            val shown = visible.take(150)
            if (shown.isNotEmpty()) DsSettingsGroup(shown.size, containerColor = cardBg, dividerStartIndent = 54.dp) { i ->
                val pkg = shown[i]
                DsSettingsRow(title = pkg.name, subtitle = pkg.version + " · " + pkg.status +
                    (pkg.installedKiB?.let { " · " + it + " KiB" } ?: "") + if (pkg.protected) " · protected" else "",
                    icon = DsRoundedIcons.Terminal, showChevron = false, onClick = { term = pkg.name })
            }
            if (visible.size > shown.size) Text(stringResource(R.string.linux_system_filter_more), style = AgclioDesign.typography.rowSubtitle)
        } else LogBox(observed.output.take(24000).ifBlank {
            if (observed.exitCode == 0) stringResource(R.string.agclio_linux_panel_no_output) else stringResource(R.string.agclio_linux_panel_unavailable)
        }.lines())
    }
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    confirmation?.let { request ->
        val label = actionLabel(request.action)
        val target = listOf(distro.title, request.value).filter { it.isNotBlank() }.joinToString(" · ")
        val canConfirm = !activePackage && !busy && requested == null
        val previewText = if (reviewingPackagePreview) request.preview?.output.orEmpty().take(24_000) else ""
        if (reviewingPackagePreview && previewText.isNotBlank()) {
            SettingsSubPage(
                title = stringResource(R.string.linux_system_package_preview),
                onBack = { confirmation = null },
                actions = {
                    DsButton(
                        text = stringResource(R.string.linux_system_package_continue),
                        enabled = canConfirm,
                        onClick = { reviewingPackagePreview = false },
                    )
                },
            ) {
                DsSectionHeader(title = label, subtitle = target)
                SelectionContainer {
                    Text(previewText, style = AgclioDesign.typography.codeBlock)
                }
            }
        } else {
            DsConfirmDialog(
                title = label,
                message = target + "\n" + stringResource(R.string.linux_system_package_confirm),
                confirmLabel = label,
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = request.action in setOf(LinuxSystemManagement.Action.REMOVE, LinuxSystemManagement.Action.UPGRADE_SYSTEM),
                confirmEnabled = canConfirm,
                onDismiss = { confirmation = null },
                onConfirm = {
                    confirmation = null
                    if (canConfirm) {
                        submitting = true
                        perform { requested = LinuxSystemManagement.startPackage(context, distro, policy, request) }
                    }
                },
            )
        }
    }
}

@Composable private fun queryLabel(q: LinuxSystemManagement.Query) = stringResource(when (q) {
    LinuxSystemManagement.Query.INSTALLED -> R.string.linux_system_installed
    LinuxSystemManagement.Query.DETAIL -> R.string.linux_system_package_detail
    LinuxSystemManagement.Query.SEARCH -> R.string.linux_system_package_search
    LinuxSystemManagement.Query.UPDATES -> R.string.linux_system_updates
    LinuxSystemManagement.Query.SOURCES -> R.string.linux_system_sources
    LinuxSystemManagement.Query.AUDIT -> R.string.linux_system_audit
})
@Composable private fun actionLabel(a: LinuxSystemManagement.Action) = stringResource(when (a) {
    LinuxSystemManagement.Action.UPDATE_INDEX -> R.string.linux_system_update_index
    LinuxSystemManagement.Action.INSTALL -> R.string.linux_system_install
    LinuxSystemManagement.Action.REMOVE -> R.string.linux_system_remove
    LinuxSystemManagement.Action.UPGRADE_ONE -> R.string.linux_system_upgrade_one
    LinuxSystemManagement.Action.UPGRADE_SYSTEM -> R.string.linux_system_upgrade_all
    LinuxSystemManagement.Action.CLEAN_CACHE -> R.string.linux_system_clean_cache
})
@Composable private fun storageLabel(category: LinuxSystemStorage.Category) = stringResource(when (category) {
    LinuxSystemStorage.Category.ROOTFS -> R.string.linux_system_rootfs
    LinuxSystemStorage.Category.HOME -> R.string.linux_system_home
    LinuxSystemStorage.Category.PACKAGE_DATABASE -> R.string.linux_system_package_db
    LinuxSystemStorage.Category.PACKAGE_CACHE -> R.string.linux_system_package_cache
    LinuxSystemStorage.Category.PROJECTIONS -> R.string.linux_system_projections
    LinuxSystemStorage.Category.IMAGE_CACHE -> R.string.linux_system_image_cache
    LinuxSystemStorage.Category.SCRATCH -> R.string.linux_system_scratch
    LinuxSystemStorage.Category.BACKUPS -> R.string.linux_backup_title
    LinuxSystemStorage.Category.SHARED_COMPONENTS -> R.string.linux_system_shared_components
    LinuxSystemStorage.Category.SHARED_PROJECTS -> R.string.linux_system_shared_projects
})

@Composable
private fun linuxPhaseLabel(name: String): String = when (name.uppercase()) {
    "STARTING" -> stringResource(R.string.agclio_linux_panel_phase_starting)
    "RUNNING", "ACTIVE", "LIVE" -> stringResource(R.string.agclio_linux_panel_phase_running)
    "STOPPING" -> stringResource(R.string.agclio_linux_panel_phase_stopping)
    "EXITED", "COMPLETED", "SUCCEEDED" -> stringResource(R.string.agclio_linux_panel_phase_success)
    "NONZERO", "FAILED", "ERROR" -> stringResource(R.string.agclio_linux_panel_phase_error)
    "CANCELLED", "CANCELED" -> stringResource(R.string.agclio_linux_panel_phase_canceled)
    "UNKNOWN" -> stringResource(R.string.agclio_linux_panel_state_unknown)
    else -> name
}

@Composable
private fun linuxBindingLabel(binding: LinuxSystemManagement.Binding): String = stringResource(when (binding) {
    LinuxSystemManagement.Binding.LOOPBACK -> R.string.agclio_linux_panel_binding_loopback
    LinuxSystemManagement.Binding.ALL_INTERFACES -> R.string.agclio_linux_panel_binding_all
    LinuxSystemManagement.Binding.SPECIFIC_ADDRESS -> R.string.agclio_linux_panel_binding_specific
    LinuxSystemManagement.Binding.UNKNOWN -> R.string.agclio_linux_panel_unknown
})

@Composable
private fun linuxRoleLabel(name: String): String = when (name.uppercase()) {
    "ACP_SESSION" -> stringResource(R.string.agclio_linux_panel_role_acp_session)
    "ACP_PROBE" -> stringResource(R.string.agclio_linux_panel_role_acp_probe)
    "ACP_TERMINAL" -> stringResource(R.string.agclio_linux_panel_role_acp_terminal)
    "OPENCODE" -> stringResource(R.string.agclio_linux_panel_role_opencode)
    "BRIDGE" -> stringResource(R.string.agclio_linux_panel_role_bridge)
    "UNSPECIFIED" -> stringResource(R.string.agclio_linux_panel_role_background)
    else -> name
}
