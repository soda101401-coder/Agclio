@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package ai.antigem.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import ai.antigem.core.resources.R
import ai.antigem.data.local.*
import ai.antigem.data.files.ExplorerNav
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.LocalAppNavigator
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import ai.antigem.ui.designsystem.*
import android.text.format.Formatter
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date
import ai.antigem.ui.designsystem.DsExpandableContent

private enum class SystemSection(val label: Int) {
    OVERVIEW(R.string.linux_system_overview), PACKAGES(R.string.linux_system_packages),
    PROCESSES(R.string.linux_system_processes), STORAGE(R.string.linux_system_storage),
    PATHS(R.string.linux_system_paths)
}
private typealias PackageConfirmation = LinuxSystemManagement.PackagePlan

@Composable
internal fun LinuxSystemManagementSettings(cardBg: Color, distro: LinuxTerminalRuntime,
    policy: LinuxExecPolicy?, enabled: Boolean, onOpenTerminal: () -> Unit,
    onOpenNetwork: () -> Unit) {
    var section by remember(distro) { mutableStateOf<SystemSection?>(null) }
    DsSettingsGroup(SystemSection.entries.size + 1, containerColor = cardBg) { index ->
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
            LinuxSystemSection(cardBg, distro, policy, item) {
                section = null
                onOpenTerminal()
            }
        }
    }
}

@Composable
private fun LinuxSystemSection(cardBg: Color, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    section: SystemSection, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val navigator = LocalAppNavigator.current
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
    var requested by remember { mutableStateOf<String?>(null) }
    val snapshot by RuntimeHostClient.snapshot.collectAsState()
    val connected by RuntimeHostClient.connected.collectAsState()
    var local by remember { mutableStateOf<List<RuntimeExecutionStatus>>(emptyList()) }
    val tabs by LocalTerminalManager.sessions.collectAsState()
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
            error = "APT 模拟检查失败，未开始执行"
        } else confirmation = prepared
    }

    LaunchedEffect(section) {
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
                while (true) {
                    local = withContext(Dispatchers.IO) { RuntimeExecutions.snapshot().filter { it.runtimeId == "app:linux:" + distro.container } }
                    delay(1000)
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
                error = "包任务启动未确认：$id。请查看运行任务状态，切勿自动重试。"
                return@LaunchedEffect
            }
        }
        snapshot?.sessions?.firstOrNull { it.requestId == id }?.let { task ->
            if (task.packageAction == null) error = task.detail ?: "包请求被拒绝，请查看运行任务"
        }
        requested = null
    }

    val actions = mutableListOf<Triple<String, Boolean, () -> Unit>>()
    val packageQueries = mutableListOf<Triple<String, Boolean, () -> Unit>>()
    fun action(label: String, available: Boolean = !busy, click: () -> Unit) { actions.add(Triple(label, available, click)) }
    when (section) {
        SystemSection.OVERVIEW -> {
            action(stringResource(R.string.runtime_host_refresh)) { perform { overview = LinuxSystemManagement.overview(context, distro, policy) } }
            overview?.let { info ->
                Text("系统镜像：" + (info.image ?: "未知") + "\n来源：" + (info.source ?: "未知"),
                    style = AntiGemDesign.typography.rowSubtitle)
                Text("运行引擎：" + (info.executor ?: "未知") + " · " + (info.mode ?: "未知") +
                    "\n" + info.executorDetail, style = AntiGemDesign.typography.rowSubtitle)
                Text("引擎版本：" + (info.executorVersion ?: "未知"), style = AntiGemDesign.typography.rowSubtitle)
                if (info.artifacts.isNotEmpty()) LogBox(info.artifacts)
                Text(stringResource(R.string.linux_system_host_info, info.hostKernel ?: "未知",
                    info.hostPageSize?.toString() ?: "未知", info.hostAbi ?: "未知"), style = AntiGemDesign.typography.rowSubtitle)
                Text(stringResource(R.string.linux_system_host_sdk, info.hostApi?.toString() ?: "未知",
                    info.targetSdk?.toString() ?: "未知"), style = AntiGemDesign.typography.rowSubtitle)
                LogBox(info.guest.output.ifBlank { "退出码：" + info.guest.exitCode }.lines())
            }
        }
        SystemSection.PACKAGES -> {
            val apt = LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT
            Hint(stringResource(R.string.linux_system_package_boundary))
            if (apt) DsTextField(value = term, onValueChange = { term = it.take(128) },
                label = stringResource(R.string.linux_system_package_name), singleLine = true,
                    placeholder = "例如 git curl htop")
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
            } else Text(stringResource(R.string.linux_system_package_terminal_only), style = AntiGemDesign.typography.rowSubtitle)
            if (!apt) action(stringResource(R.string.linux_independent_open)) {
                LocalTerminalManager.openStandaloneLinuxTerminal(context, distro, policy); onOpenTerminal()
            }
            requested?.let { Text(stringResource(R.string.runtime_host_pending, it), style = AntiGemDesign.typography.rowSubtitle) }
            val jobs = packageJobs.sortedByDescending { it.startedAt }.take(8)
            if (jobs.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.linux_settings_package_history))
                DsSettingsGroup(jobs.size, containerColor = cardBg) { index ->
                    val task = jobs[index]
                    val isExpanded = selectedPackageJob == task.requestId
                    Column(Modifier.fillMaxWidth()) {
                        DsSettingsRow(
                            title = listOfNotNull(task.packageAction, task.packageName?.takeIf { it.isNotBlank() }).joinToString(" "),
                            subtitle = (if (!connected && task.phase.active) "状态未知" else linuxPhaseLabel(task.phase.name)) +
                                " · " + DateFormat.getDateTimeInstance().format(Date(task.startedAt)),
                            icon = DsRoundedIcons.History, expanded = isExpanded,
                            onClick = { selectedPackageJob = if (isExpanded) null else task.requestId }
                        )
                        DsExpandableContent(expanded = isExpanded) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm),
                                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
                            ) {
                                Text(linuxPhaseLabel(task.phase.name) +
                                    (task.exitCode?.let { " · 退出码 " + it } ?: ""), style = AntiGemDesign.typography.rowSubtitle)
                                task.detail?.let { Hint(it) }
                                if (task.outputTail.isNotBlank()) LogBox(task.outputTail.lines())
                            }
                        }
                    }
                }
            }
        }
        SystemSection.PROCESSES -> {
            Hint(stringResource(R.string.linux_system_observation_boundary))
            action(stringResource(R.string.linux_system_guest_ps)) { perform { ports = null; currentQuery = null; result = LinuxSystemManagement.processes(context, distro, policy) } }
            action(stringResource(R.string.linux_system_ports)) { perform { result = null; currentQuery = null; ports = LinuxSystemManagement.ports(context, distro, policy) } }
            ports?.let { report ->
                Text(DateFormat.getDateTimeInstance().format(Date(report.observedAt)), style = AntiGemDesign.typography.rowSubtitle)
                if (!report.complete) DsHintBanner(text = "端口信息不完整或暂不可用", tone = DsStatusTone.WARNING)
                if (report.sockets.isEmpty()) Text("未检测到可见端口（受环境权限限制）", style = AntiGemDesign.typography.rowSubtitle)
                report.sockets.take(150).forEach { socket ->
                    Text(socket.protocol.uppercase() + " · " + (socket.family ?: "未知") + " · " + socket.address + ":" + socket.port,
                        style = AntiGemDesign.typography.rowTitle)
                    Text(linuxBindingLabel(socket.binding.name) + " · " + (socket.ownerObservation ?: "归属未知"), style = AntiGemDesign.typography.rowSubtitle)
                }
                if (report.sockets.size > 150) Text("仅显示前 150 条（共 ${report.sockets.size} 条）", style = AntiGemDesign.typography.rowSubtitle)
                if (report.diagnostics.isNotBlank()) Text(report.diagnostics, style = AntiGemDesign.typography.rowSubtitle)
            }
            Text(stringResource(R.string.runtime_local_executions_title), style = AntiGemDesign.typography.rowTitle)
            local.take(24).forEach { entry ->
                val parts = listOfNotNull(
                    linuxRoleLabel(entry.owner.role.name),
                    entry.owner.agent?.name,
                    linuxPhaseLabel(entry.phase.name),
                    entry.exitCode?.let { "退出码 $it" }
                )
                Text(parts.joinToString(" · "), style = AntiGemDesign.typography.rowSubtitle)
            }
            snapshot?.sessions.orEmpty().filter { it.environment == distro.container }.take(24).forEach { entry ->
                val kindLabel = when (entry.kind.name.uppercase()) {
                    "COMMAND" -> "后台命令"
                    "PTY" -> "持久终端"
                    else -> entry.kind.name
                }
                val phaseText = if (!connected && entry.phase.active) "状态未知" else linuxPhaseLabel(entry.phase.name)
                Text("$kindLabel · $phaseText · ${DateFormat.getDateTimeInstance().format(Date(entry.startedAt))}",
                    style = AntiGemDesign.typography.rowSubtitle)
            }
            tabs.filter { tab -> tab.runtime?.let { RuntimeEnvironments.independentDistro(it) } == distro && !tab.serviceOwned }.forEach { tab ->
                val exited by tab.isExited.collectAsState()
                Text("终端会话 · " + if (exited) "已退出" else "运行中", style = AntiGemDesign.typography.rowSubtitle)
            }
        }
        SystemSection.STORAGE -> {
            action(stringResource(R.string.runtime_host_refresh)) { perform { storage = LinuxSystemStorage.scan(context, distro) } }
            if (LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT)
                action(actionLabel(LinuxSystemManagement.Action.CLEAN_CACHE), !busy && !activePackage && requested == null) {
                    plan(LinuxSystemManagement.Action.CLEAN_CACHE)
                }
            storage?.let { report ->
                Text(stringResource(R.string.linux_system_storage_boundary), style = AntiGemDesign.typography.rowSubtitle)
                report.usage.forEach { (category, usage) ->
                    Text(storageLabel(category), style = AntiGemDesign.typography.rowTitle)
                    Text(stringResource(R.string.linux_system_storage_usage,
                        Formatter.formatFileSize(context, usage.logicalBytes), Formatter.formatFileSize(context, usage.allocatedBytes)),
                        style = AntiGemDesign.typography.rowSubtitle)
                }
                Text(stringResource(R.string.linux_system_available, Formatter.formatFileSize(context, report.availableBytes)), style = AntiGemDesign.typography.rowSubtitle)
                Text(DateFormat.getDateTimeInstance().format(Date(report.scannedAt)), style = AntiGemDesign.typography.rowSubtitle)
                if (!report.complete) DsHintBanner(text = report.warnings.joinToString("\n"), tone = DsStatusTone.WARNING)
            }
        }
        SystemSection.PATHS -> {
            Hint(stringResource(R.string.linux_system_paths_boundary))
            val paths = LinuxSystemManagement.systemPaths(distro)
            if (paths.isNotEmpty()) DsSettingsGroup(paths.size, containerColor = cardBg) { index ->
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
                                    navigator.navigateTo(AppRoute.Files)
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
        }
    }
    if (busy) {
        DsLoadingRow(stringResource(R.string.linux_system_reading))
        if (!submitting) action(stringResource(R.string.linux_maintenance_cancel), true) { work?.cancel() }
    }
    if (packageQueries.isNotEmpty()) {
        DsSectionHeader(stringResource(R.string.linux_guide_package_queries))
        DsSettingsGroup(packageQueries.size, containerColor = cardBg) { index ->
            val item = packageQueries[index]
            DsSettingsRow(title = item.first, icon = DsRoundedIcons.Search, enabled = item.second, onClick = item.third)
        }
    }
    if (actions.isNotEmpty()) {
        if (section == SystemSection.PACKAGES) DsSectionHeader(stringResource(R.string.linux_guide_package_actions))
        DsSettingsGroup(actions.size, containerColor = cardBg) { index ->
            val item = actions[index]
            val destructive = section == SystemSection.PACKAGES && item.first == stringResource(R.string.linux_system_remove)
            DsSettingsRow(title = item.first,
                icon = if (destructive) DsRoundedIcons.Delete else DsRoundedIcons.Settings,
                destructive = destructive, enabled = item.second, onClick = item.third)
        }
    }
    result?.let { observed ->
        Text("exit=" + observed.exitCode, style = AntiGemDesign.typography.rowSubtitle)
        if (currentQuery == LinuxSystemManagement.Query.INSTALLED && LinuxSystemManagement.family(distro) == LinuxSystemManagement.PackageFamily.APT && observed.exitCode == 0) {
            val entries = LinuxSystemManagement.parseInstalled(observed.output)
            val visible = entries.filter { term.isBlank() || it.name.contains(term, ignoreCase = true) }
            Text(stringResource(R.string.linux_system_list_count, visible.size, entries.size), style = AntiGemDesign.typography.rowSubtitle)
            val shown = visible.take(150)
            if (shown.isNotEmpty()) DsSettingsGroup(shown.size, containerColor = cardBg) { i ->
                val pkg = shown[i]
                DsSettingsRow(title = pkg.name, subtitle = pkg.version + " · " + pkg.status +
                    (pkg.installedKiB?.let { " · " + it + " KiB" } ?: "") + if (pkg.protected) " · protected" else "",
                    icon = DsRoundedIcons.Terminal, showChevron = false, onClick = { term = pkg.name })
            }
            if (visible.size > shown.size) Text(stringResource(R.string.linux_system_filter_more), style = AntiGemDesign.typography.rowSubtitle)
        } else LogBox(observed.output.take(24000).ifBlank {
            if (observed.exitCode == 0) "无输出记录" else "暂不可用"
        }.lines())
    }
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    confirmation?.let { request ->
        val label = actionLabel(request.action)
        DsConfirmDialog(title = label, message = distro.title + " · " + request.value + "\n" +
            stringResource(R.string.linux_system_package_confirm),
            confirmLabel = label, dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = request.action in setOf(LinuxSystemManagement.Action.REMOVE, LinuxSystemManagement.Action.UPGRADE_SYSTEM),
            confirmEnabled = !activePackage && !busy && requested == null,
            onDismiss = { confirmation = null }, onConfirm = {
                confirmation = null
                submitting = true
                perform { requested = LinuxSystemManagement.startPackage(context, distro, policy, request) }
            }, content = {
                request.preview?.let { Text(it.output.take(24000), style = AntiGemDesign.typography.rowSubtitle) }
            })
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

private fun linuxPhaseLabel(name: String): String = when (name.uppercase()) {
    "STARTING" -> "启动中"
    "RUNNING", "ACTIVE", "LIVE" -> "运行中"
    "STOPPING" -> "停止中"
    "EXITED", "COMPLETED", "SUCCEEDED" -> "正常退出"
    "NONZERO", "FAILED", "ERROR" -> "异常退出"
    "CANCELLED", "CANCELED" -> "已取消"
    "UNKNOWN" -> "状态未知"
    else -> name
}

private fun linuxBindingLabel(name: String): String = when (name.uppercase()) {
    "LOOPBACK", "LOCAL" -> "仅本机监听"
    "ANY", "ALL", "WILDCARD", "PUBLIC" -> "全部网卡监听"
    "LINK_LOCAL" -> "局域网监听"
    else -> name
}

private fun linuxRoleLabel(name: String): String = when (name.uppercase()) {
    "ACP_SESSION" -> "ACP 会话"
    "ACP_PROBE" -> "ACP 探测"
    "ACP_TERMINAL" -> "ACP 终端"
    "OPENCODE" -> "OpenCode 服务"
    "BRIDGE" -> "本地桥接服务"
    "UNSPECIFIED" -> "后台进程"
    else -> name
}
