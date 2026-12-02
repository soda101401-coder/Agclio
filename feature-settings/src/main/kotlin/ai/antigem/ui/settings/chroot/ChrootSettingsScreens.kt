package ai.antigem.ui.settings.chroot

import ai.antigem.ui.designsystem.DsSectionHeader

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.MaterialTheme

import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.chroot.ChrootConfig
import ai.antigem.data.local.chroot.ChrootDnsMode
import ai.antigem.data.local.chroot.ChrootExitBehavior
import ai.antigem.data.local.chroot.ChrootInstall
import ai.antigem.data.local.chroot.ChrootManager
import ai.antigem.data.local.chroot.ChrootNsMode
import ai.antigem.data.local.chroot.ChrootPackageBundle
import ai.antigem.data.local.chroot.ChrootScripts
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.FeatureGuideDialog
import ai.antigem.ui.settings.FeatureGuideRow
import ai.antigem.ui.settings.FeatureGuideSection
import ai.antigem.ui.settings.SettingsSubPage
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.data.local.LinuxTerminalRuntime
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// ===================================================================== Where agents run: the phone's two runtimes

/** Where agents run → This phone · Ubuntu chroot: the installs (which one is used), Manage, Install or find. */
@Composable
fun ChrootRuntimeCard(
    cardBg: Color,
    cardBorder: BorderStroke,
    onManage: (String) -> Unit,
    onInstalled: (ChrootInstall) -> Unit
) {
    val context = LocalContext.current
    val installs by ChrootManager.installs.collectAsState()
    val activePath by ChrootManager.activePath.collectAsState()
    val found by ChrootManager.found.collectAsState()
    var showSetup by remember { mutableStateOf(false) }
    LaunchedEffect(installs.size) { if (installs.isNotEmpty()) ChrootManager.scan(context) }
    if (showSetup) {
        ChrootSetupDialog(onDismiss = { showSetup = false }) { inst ->
            showSetup = false
            onInstalled(inst)
        }
    }
    if (installs.isEmpty()) {
        DsEmptyState(icon = DsRoundedIcons.Runtime, title = "尚未安装 Ubuntu",
            subtitle = if (!ai.antigem.data.preferences.AppBuildConfig.hasChroot)
                "需要 Root 手机及 Agclio chroot 版本" else "需要 Root 权限")
    } else {
        DsSettingsGroup(installs.size, containerColor = cardBg) { index ->
            val inst = installs[index]
            val state = found?.firstOrNull { it.path == inst.path }
            val selected = inst.path == activePath
            val status = when { state == null -> null; state.running -> "运行中"; state.mounted -> "已挂载"; else -> "已停止" }
            DsSettingsRow(title = inst.name, leading = { LinuxDistroBrandLogo(LinuxTerminalRuntime.UBUNTU.name) },
                subtitle = listOfNotNull("${inst.os} · ${inst.user}", status, if (inst.legacy) "第一版" else null).joinToString(" · "),
                trailing = {
                    if (installs.size > 1) DsRadioButton(selected = selected, onClick = { ChrootManager.setSelected(context, inst.path) })
                    else if (selected) Text("已选择", style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }, showChevron = true, onClick = { onManage(inst.path) })
        }
        if (installs.size > 1) ChrootNote("切换环境后，在 Ubuntu 管理中重启桥接使其生效。")
    }
    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(title = when {
            !ai.antigem.data.preferences.AppBuildConfig.hasChroot -> "获取 chroot 版本"
            installs.isEmpty() -> "安装或查找 Ubuntu"
            else -> "添加 Ubuntu 环境"
        }, icon = DsRoundedIcons.Add, showChevron = true, onClick = { showSetup = true })
    }
}

/** Where agents run → This phone · Termux: installed or not, install, and the full app wipe. */
@Composable
fun TermuxRuntimeCard(
    cardBg: Color,
    cardBorder: BorderStroke,
    onInstall: () -> Unit,
    onInstalled: () -> Unit = {}
) {
    val context = LocalContext.current
    val installerState by LocalEnvironmentManager.installerState.collectAsState()
    val installed = remember(installerState) { LocalEnvironmentManager.isTermuxInstalled(context) }
    LaunchedEffect(installerState) {
        if (installerState is ai.antigem.data.local.LocalInstallerState.Success) onInstalled()
    }
    ChrootSection(
        "Agclio",
        if (installed) stringResource(R.string.agclio_ui_runtime_installed)
        else stringResource(R.string.agclio_ui_runtime_not_installed),
        DsRoundedIcons.Terminal, AppColors.accentIndigo, cardBg, cardBorder
    ) {
        if (!installed) {
            DsButton(text = "安装 Agclio 的环境", onClick = onInstall)
        }
    }
}

private enum class ChrootManagePage(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    CONFIG("挂载与网络设置", DsRoundedIcons.Settings),
    PACKAGES("软件包", DsRoundedIcons.Package),
    PROCESSES("进程", DsRoundedIcons.Memory),
    MOUNTS("挂载目录", DsRoundedIcons.List),
    STORAGE("存储管理", DsRoundedIcons.Archive),
    USER("用户与权限", DsRoundedIcons.Account),
    BACKUP("备份与恢复", DsRoundedIcons.BackupRestore),
    MAINTENANCE("修复与删除", DsRoundedIcons.AutoFix),
    EXIT("退出行为", DsRoundedIcons.Power),
    DIAGNOSTICS("高级诊断", DsRoundedIcons.About)
}

// ===================================================================== Where agents run → Ubuntu chroot (its own page)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChrootManageScreen(
    path: String?,
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenTerminal: () -> Unit,
    onDeleted: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val installs by ChrootManager.installs.collectAsState()
    val activePath by ChrootManager.activePath.collectAsState()
    val install = if (path != null) installs.firstOrNull { it.path == path }
        else installs.firstOrNull { it.path == activePath } ?: installs.firstOrNull()
    val status by ChrootManager.status.collectAsState()
    val task by ChrootManager.task.collectAsState()
    val probe by ChrootManager.probe.collectAsState()
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var page by remember(path) { mutableStateOf<ChrootManagePage?>(null) }
    var confirmUnmount by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleteText by remember { mutableStateOf("") }
    var deleteMounts by remember { mutableStateOf<Result<List<Pair<Int, String>>>?>(null) }
    var exitBehavior by remember { mutableStateOf(ChrootManager.exitBehavior(context)) }
    var showGuide by remember { mutableStateOf(false) }

    if (install == null) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            DsEmptyState(icon = DsRoundedIcons.Runtime, title = "Ubuntu chroot 不可用")
        }
        return
    }
    val isActiveRuntime = AuthPreferences.getInstance(context).isChrootModeSync() && install.path == activePath
    val s = status?.takeIf { it.path == install.path }
    var confirmStopLegacyBridge by remember(install.path, s?.bridgePid) { mutableStateOf(false) }
    var usage by remember(install.path) { mutableStateOf<ai.antigem.data.local.chroot.ChrootUsage?>(null) }
    var usageBusy by remember(install.path) { mutableStateOf(false) }

    var showRestore by remember { mutableStateOf(false) }
    var backupFormat by remember { mutableStateOf(ChrootManager.BackupFormat.GZIP) }
    fun startBackup(uri: android.net.Uri, format: ChrootManager.BackupFormat) {
        ChrootManager.runTask(context, "正在备份 ${install.name}") { log ->
            ChrootManager.backup(context, install, uri, format, clean = false, totalKbHint = usage?.totalKb, onLine = log)
        }
    }
    val gzLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument(ChrootManager.BackupFormat.GZIP.mime)
    ) { uri -> if (uri != null) startBackup(uri, ChrootManager.BackupFormat.GZIP) }
    val xzLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument(ChrootManager.BackupFormat.XZ.mime)
    ) { uri -> if (uri != null) startBackup(uri, ChrootManager.BackupFormat.XZ) }
    val imageLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { tree ->
        if (tree != null) ChrootManager.runTask(context, "正在导出干净镜像") { log ->
            ChrootManager.exportCleanImage(context, install, tree, usage?.totalKb, log)
        }
    }
    if (showRestore) {
        ChrootSetupDialog(onDismiss = { showRestore = false }, restore = true) { inst ->
            showRestore = false
            message = "已恢复为 ${inst.name}：在“智能体运行位置”中选择它即可使用。" to false
        }
    }

    fun measure() {
        if (usageBusy) return
        usageBusy = true
        scope.launch {
            try { usage = ChrootManager.refreshUsage(context, install) }
            finally { usageBusy = false }
        }
    }

    LaunchedEffect(install.path) {
        ChrootManager.refreshStatus(context, install)
        if (probe == null) ChrootManager.probe(context)
    }
    LaunchedEffect(install.path, page) {
        if (page == ChrootManagePage.STORAGE && usage == null) measure()
    }

    fun action(label: String, block: suspend () -> ChrootManager.SuResult?) {
        if (busy != null) return
        busy = label
        message = null
        scope.launch {
            val r = try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { ChrootManager.SuResult(-1, emptyList(), e.message ?: "$e") }
                finally { busy = null }
            if (r != null) message = (if (r.ok) "$label：完成" else "$label 失败：${r.message()}") to !r.ok
            ChrootManager.refreshStatus(context, install)
        }
    }

    // ---------------- dialogs
    if (confirmStopLegacyBridge) DsConfirmDialog(title = "停止旧 Bridge", message = "仅停止检测到的旧 Bridge 进程。依赖该进程的旧服务可能中断；不会删除用户文件。",
        confirmLabel = "停止", dismissLabel = "取消", destructive = true,
        confirmEnabled = busy == null && isActiveRuntime && s?.bridgePid != null,
        onDismiss = { confirmStopLegacyBridge = false }, onConfirm = {
            confirmStopLegacyBridge = false
            if (busy == null && isActiveRuntime && s?.bridgePid != null) action("停止旧 Bridge") { ChrootManager.stopBridge(context, install) }
        })
    confirmUnmount?.let { mp ->
        DsConfirmDialog(
            title = "取消挂载？",
            message = "$mp\n\nchroot 中正在使用它的程序可能停止工作，直到 chroot 重启。",
            confirmLabel = "取消挂载",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = { confirmUnmount = null; action("取消挂载") { ChrootManager.unmount(context, mp, install) } },
            onDismiss = { confirmUnmount = null }
        )
    }
    if (confirmDelete) {
        LaunchedEffect(Unit) {
            deleteMounts = null
            deleteMounts = ChrootManager.mountsEverywhere(context, install)
        }
        DsConfirmDialog(
            title = "删除 ${install.name}？",
            confirmLabel = "永久删除",
            dismissLabel = "取消",
            destructive = true,
            confirmEnabled = deleteText.trim() == install.name && deleteMounts != null,
            onConfirm = {
                confirmDelete = false
                val wasActive = isActiveRuntime
                ChrootManager.runTask(context, "正在删除 ${install.name}") { log ->
                    if (wasActive) LocalServerManager.stopServerCompletely()
                    ChrootManager.delete(context, install, log).also { r ->
                        if (r.ok && wasActive) ChrootManager.reopenApp(context)
                        else if (r.ok) scope.launch { onDeleted() }
                    }
                }
            },
            onDismiss = { confirmDelete = false }
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                Text(
                    "将永久删除 ${install.path} 中的全部内容：用户主目录、已安装的软件包、智能体登录信息，以及在其中进行的聊天" +
                        (usage?.let { "（${formatKb(it.totalKb)}）" } ?: "") + "。此操作无法撤销。",
                    style = AntiGemDesign.typography.rowSubtitle
                )
                Text("当前已挂载内容（所有命名空间）：", style = AntiGemDesign.typography.rowTitle)
                when (val m = deleteMounts) {
                    null -> DsLoadingRow("检查中…")
                    else -> m.fold(
                        onSuccess = { list ->
                            if (list.isEmpty()) Text("无。", style = AntiGemDesign.typography.rowSubtitle, color = AppColors.success)
                            list.forEach { (pid, mp) ->
                                Text(
                                    "• ${mp.removePrefix(install.path).ifEmpty { "/" }}" + if (pid == 1) "（Android 的命名空间）" else "（进程 $pid 的命名空间）",
                                    style = AntiGemDesign.typography.codeInline, color = AppColors.warning
                                )
                            }
                            if (list.isNotEmpty()) ChrootNote("删除前会先取消挂载；共享的手机存储与系统目录不会被删除，若仍有残留挂载将拒绝删除。")
                        },
                        onFailure = { Text("无法检查：${it.message}", style = AntiGemDesign.typography.rowSubtitle, color = AppColors.danger) }
                    )
                }
                if (isActiveRuntime) {
                    DsHintBanner(
                        text = "它正在使用中：桥接和智能体会停止，手机将切回 Agclio 内置环境，删除完成后应用会重启。",
                        icon = DsRoundedIcons.About,
                        tone = DsStatusTone.WARNING
                    )
                }
                DsTextField(
                    value = deleteText,
                    onValueChange = { deleteText = it },
                    label = "输入 ${install.name} 以确认",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
    task?.let { t ->
        DsConfirmDialog(
            title = t.title,
            confirmLabel = "关闭",
            dismissLabel = if (t.running) "运行中" else "返回",
            confirmEnabled = !t.running,
            onConfirm = { ChrootManager.clearTask() },
            onDismiss = { if (!t.running) ChrootManager.clearTask() }
        ) {
            if (t.running) {
                DsLoadingRow("运行中…")
            } else {
                DsHintBanner(
                    text = if (t.exitCode == 0) "已完成" else "失败（退出码 ${t.exitCode}）",
                    icon = if (t.exitCode == 0) DsRoundedIcons.Success else DsRoundedIcons.Error,
                    tone = if (t.exitCode == 0) DsStatusTone.SUCCESS else DsStatusTone.DANGER
                )
            }
            ChrootLog(t.lines, maxHeight = 320)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = chrootColumnSpacing) {
        // ---------------- overview
        val procs = s?.processCount ?: 0
        val mounted = s != null && s.error == null && (s.holderPid != null || s.mounts.isNotEmpty())
        val (stateText, stateColor) = when {
            s == null -> "检查中…" to MaterialTheme.colorScheme.onSurfaceVariant
            s.error != null -> (s.error ?: "未知错误") to AppColors.danger
            procs > 0 -> "运行中 · $procs 个进程" + (s.sinceEpochSec?.let { " · 已运行 ${formatAge(it)}" } ?: "") to AppColors.success
            mounted -> "已挂载，无进程运行" to AppColors.warning
            else -> "已停止" to MaterialTheme.colorScheme.onSurfaceVariant
        }
        ChrootSection(
            install.name,
            "${install.os} · ${install.arch} · 用户 ${install.user}" + if (install.uid >= 0) "（uid ${install.uid}）" else "",
            DsRoundedIcons.Memory, stateColor, cardBg, cardBorder
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                Text(stateText, style = AntiGemDesign.typography.rowTitle, color = stateColor, modifier = Modifier.weight(1f, fill = false))
                if (isActiveRuntime) ChrootTag("使用中", AppColors.success)
                if (install.legacy) ChrootTag("第一版", AppColors.warning)
            }
            val free = runCatching { android.os.StatFs("/data").availableBytes }.getOrDefault(-1L)
            Text(
                (usage?.let { "占用 ${formatKb(it.totalKb)}" } ?: if (usageBusy) "正在测量大小…" else "大小未知") +
                    (if (free >= 0) " · /data 可用 ${formatBytes(free)}" else ""),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(top = 2.dp)
            )
            if (isActiveRuntime && s != null && s.error == null) {
                Text(
                    if (s.bridgePid != null) "检测到旧 Bridge（pid ${s.bridgePid}）" else "终端与系统管理",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = if (s.bridgePid != null) AppColors.warning else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (install.legacy) ChrootNote("由第一版 chroot 安装。通过“智能体运行位置 → 安装另一个 / 查找已有的 → 接管”，可让 Agclio 完整管理它。", AppColors.warning)
            message?.let { (text, isError) ->
                Spacer(Modifier.height(6.dp))
                DsHintBanner(
                    text = text,
                    icon = if (isError) DsRoundedIcons.Error else DsRoundedIcons.Success,
                    tone = if (isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS
                )
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                if (procs > 0 || mounted) {
                    DsButton(
                        text = "停止",
                        enabled = busy == null,
                        kind = DsButtonKind.SECONDARY,
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            action("停止") {
                                ChrootManager.stop(context, install)
                            }
                        }
                    )
                }
                if (!mounted) {
                    DsButton(
                        text = "启动",
                        enabled = busy == null,
                        leadingIcon = DsRoundedIcons.Play,
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            action("启动") {
                                val r = ChrootManager.start(context, install)
                                ChrootManager.SuResult(if (r.ok) 0 else 1, emptyList(), r.message)
                            }
                        }
                    )
                }
                if (isActiveRuntime && s?.bridgePid != null) {
                    DsButton(
                        text = "停止旧 Bridge",
                        enabled = busy == null,
                        kind = DsButtonKind.DANGER,
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = { confirmStopLegacyBridge = true }
                    )
                }
                if (isActiveRuntime) {
                    DsButton(
                        text = "终端",
                        kind = DsButtonKind.SECONDARY,
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = { LocalTerminalManager.createNewSession(context, sessionTitle = install.user); onOpenTerminal() }
                    )
                    DsButton(
                        text = "root 终端",
                        kind = DsButtonKind.SECONDARY,
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            LocalTerminalManager.createNewSession(context, initialCommand = "sudo -i", sessionTitle = "root"); onOpenTerminal()
                        }
                    )
                }
                DsButton(
                    text = "刷新",
                    enabled = busy == null,
                    kind = DsButtonKind.TEXT,
                    onClick = { action("刷新") { ChrootManager.refreshStatus(context, install); null } }
                )
            }
            busy?.let { DsLoadingRow("$it…") }
        }

        DsSectionHeader(stringResource(R.string.linux_settings_system))
        val systemPages = listOf(ChrootManagePage.CONFIG, ChrootManagePage.PACKAGES, ChrootManagePage.PROCESSES,
            ChrootManagePage.MOUNTS, ChrootManagePage.STORAGE, ChrootManagePage.USER)
        DsSettingsGroup(systemPages.size, containerColor = cardBg) { index ->
            val item = systemPages[index]
            DsSettingsRow(title = item.title, icon = item.icon,
                enabled = item != ChrootManagePage.CONFIG || (s?.config != null && s.error == null),
                showChevron = true, onClick = { page = item })
        }
        DsSectionHeader(stringResource(R.string.linux_settings_maintenance))
        val maintenancePages = listOf(ChrootManagePage.BACKUP, ChrootManagePage.MAINTENANCE,
            ChrootManagePage.EXIT, ChrootManagePage.DIAGNOSTICS)
        DsSettingsGroup(maintenancePages.size, containerColor = cardBg) { index ->
            val item = maintenancePages[index]
            DsSettingsRow(title = item.title, icon = item.icon, showChevron = true, onClick = { page = item })
        }

        page?.let { selectedPage ->
            SettingsSubPage(title = selectedPage.title, onBack = { page = null },
                titleLeading = { LinuxDistroBrandLogo(LinuxTerminalRuntime.UBUNTU.name, size = BrandLogoSizes.Title) }) {
                when (selectedPage) {
                    ChrootManagePage.MOUNTS -> {
                        // ---------------- mounts
                        ChrootSection(
                            "挂载",
                            "当前已挂载目录" + (s?.let { if (it.holderPid != null) "（私有命名空间）" else if (it.mounts.isNotEmpty()) "（Android 命名空间）" else "" } ?: ""),
                            DsRoundedIcons.List, AppColors.accentIndigo, cardBg, cardBorder
                        ) {
                            val mounts = s?.mounts.orEmpty()
                            if (mounts.isEmpty()) Text("没有挂载任何内容。", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            mounts.forEach { m ->
                                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            m.mountPoint.removePrefix(install.path).ifEmpty { "/（rootfs 绑定）" },
                                            style = AntiGemDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text("${m.fsType} · ${m.source}${if (m.readOnly) " · 只读" else ""}", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (m.mountPoint != install.path) {
                                        DsButton(
                                            text = "取消挂载",
                                            enabled = busy == null,
                                            kind = DsButtonKind.TEXT,
                                            contentColor = AppColors.danger,
                                            minHeight = AntiGemDesign.sizes.touchTarget,
                                            onClick = { confirmUnmount = m.mountPoint }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    ChrootManagePage.CONFIG -> {
                        // ---------------- settings (chroot.conf)
                        val conf = s?.config
                        if (conf != null && s.error == null) ChrootConfigSection(install, conf, cardBg, cardBorder, busy == null) { newConf ->
                            action("保存设置") { ChrootManager.saveConfig(context, install, newConf) }
                        }
                    }
                    ChrootManagePage.STORAGE -> {
                        // ---------------- storage details
                        ChrootSection("存储", usage?.let { "共 ${formatKb(it.totalKb)}" } ?: "空间使用分布", DsRoundedIcons.Runtime, AppColors.info, cardBg, cardBorder) {
                            val u = usage
                            if (u != null && u.totalKb > 0) {
                                val parts = listOf(
                                    "home" to "主目录", "usr" to "程序（/usr）", "var/lib/apt/lists" to "apt 软件包列表",
                                    "var/cache/apt" to "apt 下载缓存", "opt" to "/opt", "tmp" to "/tmp", "root" to "root 主目录"
                                ).mapNotNull { (k, label) -> u.partsKb[k]?.takeIf { it > 0 }?.let { label to it } }
                                val other = (u.totalKb - parts.sumOf { it.second }).coerceAtLeast(0)
                                (parts + ("其他" to other)).sortedByDescending { it.second }.forEach { (label, kb) ->
                                    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                                        Row {
                                            Text(label, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                                            Text(formatKb(kb), style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface)
                                        }
                                        DsProgress(progress = (kb.toFloat() / u.totalKb).coerceIn(0f, 1f), modifier = Modifier.padding(top = 2.dp))
                                    }
                                }
                            } else if (usageBusy) DsLoadingRow("测量中…")
                            Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), modifier = Modifier.padding(top = 6.dp)) {
                                DsButton(
                                    text = if (usageBusy) "测量中…" else "重新测量",
                                    enabled = !usageBusy,
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = AntiGemDesign.sizes.touchTarget,
                                    onClick = { measure() }
                                )
                                DsButton(
                                    text = "清理 apt 缓存",
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = AntiGemDesign.sizes.touchTarget,
                                    onClick = {
                                        ChrootManager.runTask(context, "正在清理 apt 缓存") { log -> ChrootManager.execAsRoot(context, install.path, ChrootScripts.CLEAN_SCRIPT, log) }
                                    }
                                )
                            }
                        }
                    }
                    ChrootManagePage.BACKUP -> {
                        // ---------------- backup & restore
                        ChrootSection(
                            "备份与恢复",
                            "打包此 Ubuntu 完整文件系统（不含 /sdcard、USB、/proc 及共享文件夹）",
                            DsRoundedIcons.BackupRestore, AppColors.info, cardBg, cardBorder
                        ) {
                            ChrootManager.BackupFormat.entries.forEach { f ->
                                ChrootRadioRow(f.label, null, backupFormat == f) { backupFormat = f }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), modifier = Modifier.padding(top = 4.dp)) {
                                DsButton(
                                    text = "备份…",
                                    enabled = task?.running != true,
                                    minHeight = AntiGemDesign.sizes.touchTarget,
                                    onClick = {
                                        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                                        val fileName = "${install.name}-$date.${backupFormat.ext}"
                                        if (backupFormat == ChrootManager.BackupFormat.GZIP) gzLauncher.launch(fileName) else xzLauncher.launch(fileName)
                                    }
                                )
                                DsButton(
                                    text = "恢复备份…",
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = AntiGemDesign.sizes.touchTarget,
                                    onClick = { showRestore = true }
                                )
                                DsButton(
                                    text = "导出干净镜像…",
                                    enabled = task?.running != true,
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = AntiGemDesign.sizes.touchTarget,
                                    onClick = { imageLauncher.launch(null) }
                                )
                            }
                            if (mounted && s?.holderPid == null) ChrootNote("它的挂载位于 Android 命名空间中（全局模式）：备份前请先停止它。", AppColors.warning)
                        }
                    }
                    ChrootManagePage.PACKAGES -> {
                        // ---------------- packages
                        ChrootPackagesSection(install, cardBg, cardBorder)
                    }
                    ChrootManagePage.USER -> {
                        // ---------------- user
                        ChrootUserSection(install, cardBg, cardBorder)
                    }
                    ChrootManagePage.EXIT -> {
                        // ---------------- exit
                        ChrootSection("Agclio 退出时", "从菜单或通知退出时的 chroot 行为（划掉 App 不会停止运行）", DsRoundedIcons.Power, AppColors.warning, cardBg, cardBorder) {
                            ChrootExitBehavior.entries.forEach { b ->
                                ChrootRadioRow(b.label, b.description, exitBehavior == b) {
                                    exitBehavior = b
                                    ChrootManager.setExitBehavior(context, b)
                                }
                            }
                        }
                    }
                    ChrootManagePage.PROCESSES -> {
                        // ---------------- processes
                        ChrootSection("进程", "当前有 $procs 个进程在运行", DsRoundedIcons.Memory, AppColors.accentTeal, cardBg, cardBorder) {
                            Column {
                                    s?.processes.orEmpty().forEach { p ->
                                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text("${p.pid}", style = AntiGemDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(56.dp))
                                            Text(p.command, style = AntiGemDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, modifier = Modifier.weight(1f))
                                            DsButton(
                                                text = "结束",
                                                enabled = busy == null,
                                                kind = DsButtonKind.TEXT,
                                                contentColor = AppColors.danger,
                                                onClick = { action("结束 ${p.pid}") { ChrootManager.killProcess(context, p.pid, install) } }
                                            )
                                        }
                                    }
                                }
                        }
                    }
                    ChrootManagePage.MAINTENANCE -> {
                        // ---------------- repair, about
                        ChrootSection("修复", "重新配置网络组、用户（Agclio 的 uid）和 DNS", DsRoundedIcons.AutoFix, AppColors.accentAlt, cardBg, cardBorder) {
                            DsButton(
                                text = "修复",
                                kind = DsButtonKind.SECONDARY,
                                minHeight = AntiGemDesign.sizes.touchTarget,
                                onClick = {
                                    ChrootManager.runTask(context, "正在修复 ${install.name}") { log ->
                                        val st = ChrootManager.start(context, install, onLine = log)
                                        if (!st.ok) return@runTask ChrootManager.SuResult(1, emptyList(), st.message)
                                        ChrootManager.execAsRoot(
                                            context, install.path,
                                            ChrootScripts.userScript(install.user, android.os.Process.myUid(), "", sudoNoPassword = true, keepSudoers = true), log
                                        )
                                    }
                                }
                            )
                        }
                        ChrootSection("删除与移除", null, DsRoundedIcons.Delete, AppColors.danger, cardBg, cardBorder) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                                DsButton(
                                    text = "删除此 Ubuntu…",
                                    enabled = busy == null,
                                    kind = DsButtonKind.DANGER,
                                    leadingIcon = DsRoundedIcons.Delete,
                                    minHeight = AntiGemDesign.sizes.touchTarget,
                                    onClick = { deleteText = ""; confirmDelete = true }
                                )
                                if (!isActiveRuntime) {
                                    DsButton(
                                        text = "移除记录（保留文件）",
                                        kind = DsButtonKind.TEXT,
                                        onClick = { ChrootManager.forget(context, install.path); onDeleted() }
                                    )
                                }
                            }
                        }
                
                    }
                    ChrootManagePage.DIAGNOSTICS -> {
                        ChrootSection("关于此手机", null, DsRoundedIcons.About, MaterialTheme.colorScheme.onSurfaceVariant, cardBg, cardBorder) {
                            val p = probe
                            ChrootKeyValue("Root", p?.rootManager ?: "…")
                            ChrootKeyValue("挂载工具", p?.let { if (it.canPrivateNs) "unshare + nsenter (${it.busybox ?: "toybox"})" else "不支持 unshare/nsenter" } ?: "…")
                            ChrootKeyValue("SELinux", p?.selinux ?: "…")
                            ChrootKeyValue("内核", p?.kernel ?: "…")
                            ChrootKeyValue("环境目录", install.path, mono = true)
                            ChrootKeyValue("来源", install.source)
                            ChrootKeyValue("控制脚本", ChrootManager.ctlFile(context).absolutePath, mono = true)
                        }
                    }
                }
            }
        }

        FeatureGuideRow(
            title = "Ubuntu chroot 使用指南",
            subtitle = "挂载命名空间安全、共享文件夹、备份与干净镜像导出说明",
            onClick = { showGuide = true }
        )
    }

    if (showGuide) {
        FeatureGuideDialog(title = "Ubuntu chroot 使用指南", onDismiss = { showGuide = false }) {
            FeatureGuideSection("运行与管理",
                "Ubuntu chroot 需要 Root 权限。启动和停止作用于选中的 Ubuntu 实例。",
                "系统管理用于软件包、存储、用户、挂载和网络配置；修改挂载后需要重新启动该实例。",
                "修复、删除与移除记录位于环境维护。删除前请确认备份。")
            FeatureGuideSection("挂载命名空间与存储安全",
                "私有命名空间（推荐）：/dev、/proc、/sdcard 的挂载限制在 chroot 命名空间。",
                "全局命名空间：挂载对整台手机可见，运行期间切勿用外部文件管理器删除 rootfs。",
                "共享文件夹默认可写；仅需读取时建议勾选只读。")
            FeatureGuideSection("备份、恢复与干净镜像",
                "备份保留用户、主目录、设置与 apt 软件包，排除 /sdcard、USB 卷与 /proc。",
                "恢复作为新副本安装，不会覆盖现有实例。",
                "干净镜像去除主目录、登录凭据与日志，用于本地归档或离线导入。")
        }
    }
}

@Composable
private fun ChrootConfigSection(install: ChrootInstall, conf: ChrootConfig, cardBg: Color, cardBorder: BorderStroke, enabled: Boolean, onSave: (ChrootConfig) -> Unit) {
    val context = LocalContext.current
    var sdcard by remember(conf) { mutableStateOf(conf.mountSdcard) }
    var sdcardRo by remember(conf) { mutableStateOf(conf.sdcardReadOnly) }
    var storage by remember(conf) { mutableStateOf(conf.mountStorage) }
    var dnsAuto by remember(conf) { mutableStateOf(conf.dnsMode == ChrootDnsMode.AUTO) }
    var dns by remember(conf) { mutableStateOf(conf.customDns.joinToString(", ").ifBlank { "1.1.1.1, 8.8.8.8" }) }
    var shm by remember(conf) { mutableStateOf(conf.shmMb.toString()) }
    var ns by remember(conf) { mutableStateOf(conf.nsMode) }
    var binds by remember(conf) { mutableStateOf(conf.binds) }
    val inApp = ChrootManager.isInAppStorage(context, install.path)
    val dnsList = dns.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }

    ChrootSection("设置", "保存到 rootfs（.antigem/chroot.conf）；挂载会在 chroot 下次启动时生效", DsRoundedIcons.Settings, AppColors.primary, cardBg, cardBorder) {
        ChrootSwitchRow("将手机存储挂载到 /sdcard", null, sdcard) { sdcard = it }
        if (sdcard) ChrootSwitchRow("只读 /sdcard", "chroot 中的程序无法修改或删除手机上的文件", sdcardRo) { sdcardRo = it }
        if (sdcard) ChrootSwitchRow(
            "USB 驱动器和 SD 卡（/storage）",
            if (sdcardRo) "在 /sdcard 为只读时关闭（否则可通过 /storage 写入手机存储）"
            else "/storage/… 下的所有卷，也包括 chroot 运行时插入的驱动器",
            storage && !sdcardRo, enabled = !sdcardRo
        ) { storage = it }
        ChrootNote("用于 OTG 上 fastboot / adb / 串口的 USB 设备：/dev/bus/usb，${install.user} 可使用（Android 的 usb 组；旧版安装请先运行一次修复）。")
        ChrootSwitchRow("自动 DNS", "每次启动都使用手机的 DNS 服务器", dnsAuto) { dnsAuto = it }
        if (!dnsAuto) DsTextField(value = dns, onValueChange = { dns = it }, label = "DNS 服务器", singleLine = true, modifier = Modifier.fillMaxWidth())
        DsTextField(
            value = shm,
            onValueChange = { shm = it.filter(Char::isDigit).take(5) },
            label = "/dev/shm 大小（MB）",
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
        )
        Spacer(Modifier.height(6.dp))
        Text("挂载命名空间", style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface)
        ChrootRadioRow(ChrootNsMode.PRIVATE.label, "仅在 chroot 自身的命名空间内挂载：外部无法通过 rootfs 访问 /sdcard。", ns == ChrootNsMode.PRIVATE) { ns = ChrootNsMode.PRIVATE }
        ChrootRadioRow(ChrootNsMode.GLOBAL.label, "挂载对整个手机可见，直到停止。高级选项；不适用于 App 存储实例。", ns == ChrootNsMode.GLOBAL, enabled = !inApp) { ns = ChrootNsMode.GLOBAL }
        Spacer(Modifier.height(6.dp))
        ChrootFoldersEditor(user = install.user, binds = binds) { binds = it }
        val valid = dnsAuto || (dnsList.isNotEmpty() && dnsList.all { ChrootManager.isDnsServer(it) })
        Spacer(Modifier.height(8.dp))
        DsButton(
            text = "保存设置",
            enabled = enabled && valid,
            onClick = {
                onSave(
                    conf.copy(
                        nsMode = ns, mountSdcard = sdcard, sdcardReadOnly = sdcardRo, mountStorage = storage,
                        shmMb = shm.toIntOrNull()?.coerceIn(16, 8192) ?: conf.shmMb,
                        dnsMode = if (dnsAuto) ChrootDnsMode.AUTO else ChrootDnsMode.CUSTOM,
                        customDns = if (dnsAuto) conf.customDns else dnsList, binds = binds
                    )
                )
            }
        )
        if (ns != conf.nsMode) ChrootNote("命名空间的更改会在“停止 → 启动”后生效。", AppColors.warning)
        if (binds != conf.binds) ChrootNote("先保存，再“停止 → 启动”：共享文件夹会在 chroot 启动时挂载。", AppColors.warning)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChrootPackagesSection(install: ChrootInstall, cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    var bundles by remember { mutableStateOf(emptySet<ChrootPackageBundle>()) }
    var extra by remember { mutableStateOf("") }
    val names = extra.split(Regex("[\\s,]+")).filter { it.isNotBlank() }
    ChrootSection("软件包", "chroot 内使用 apt（以 root 身份）", DsRoundedIcons.Package, AppColors.success, cardBg, cardBorder) {
        ChrootPackageBundle.entries.forEach { b ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                DsCheckbox(checked = b in bundles, onCheckedChange = { on -> bundles = if (on) bundles + b else bundles - b })
                Column(Modifier.weight(1f)) {
                    Text(b.title, style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface)
                    Text(b.description, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        DsTextField(value = extra, onValueChange = { extra = it }, label = "软件包（以空格分隔）", modifier = Modifier.fillMaxWidth())
        val bad = names.filter { !ChrootScripts.isPackageName(it) }
        if (bad.isNotEmpty()) ChrootNote("不是有效的软件包名：${bad.joinToString(" ")}", AppColors.danger)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), modifier = Modifier.padding(top = 8.dp)) {
            DsButton(
                text = "安装",
                enabled = (bundles.isNotEmpty() || names.isNotEmpty()) && bad.isEmpty(),
                minHeight = AntiGemDesign.sizes.touchTarget,
                onClick = {
                    val pkgs = bundles.flatMap { it.packages } + names
                    val node = bundles.any { it.nodeJs }
                    ChrootManager.runTask(context, "正在安装软件包") { log ->
                        ChrootManager.execAsRoot(context, install.path, ChrootScripts.packagesScript(pkgs, node, upgrade = false), log)
                    }
                    bundles = emptySet(); extra = ""
                }
            )
            DsButton(
                text = "更新并升级全部",
                kind = DsButtonKind.SECONDARY,
                minHeight = AntiGemDesign.sizes.touchTarget,
                onClick = {
                    ChrootManager.runTask(context, "正在更新 Ubuntu") { log ->
                        ChrootManager.execAsRoot(context, install.path, ChrootScripts.packagesScript(emptyList(), nodeJs = false, upgrade = true), log)
                    }
                }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChrootUserSection(install: ChrootInstall, cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    var password by remember { mutableStateOf("") }
    ChrootSection(
        "用户 ${install.user}",
        "它的 uid 就是 Agclio 自己的（${android.os.Process.myUid()}），因此它与 App 共享的文件同时属于两者",
        DsRoundedIcons.Account, AppColors.accentPink, cardBg, cardBorder
    ) {
        DsPasswordField(
            value = password,
            onValueChange = { password = it.replace("\n", "") },
            label = "新密码",
            showDescription = "显示密码",
            hideDescription = "隐藏密码",
            modifier = Modifier.fillMaxWidth()
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm), modifier = Modifier.padding(top = 8.dp)) {
            DsButton(
                text = "设置密码",
                enabled = password.isNotBlank(),
                kind = DsButtonKind.SECONDARY,
                minHeight = AntiGemDesign.sizes.touchTarget,
                onClick = {
                    val p = password
                    password = ""
                    ChrootManager.runTask(context, "正在修改密码") { log -> ChrootManager.execAsRoot(context, install.path, ChrootScripts.passwordScript(install.user, p), log) }
                }
            )
            DsButton(
                text = "sudo：免密码",
                kind = DsButtonKind.SECONDARY,
                minHeight = AntiGemDesign.sizes.touchTarget,
                onClick = {
                    ChrootManager.runTask(context, "设置免密码 sudo") { log -> ChrootManager.execAsRoot(context, install.path, ChrootScripts.sudoScript(install.user, true), log) }
                }
            )
            DsButton(
                text = "sudo：需要密码",
                kind = DsButtonKind.SECONDARY,
                minHeight = AntiGemDesign.sizes.touchTarget,
                onClick = {
                    ChrootManager.runTask(context, "设置 sudo 需要密码") { log -> ChrootManager.execAsRoot(context, install.path, ChrootScripts.sudoScript(install.user, false), log) }
                }
            )
        }
        ChrootNote("“sudo：需要密码”需要先设置密码。")
    }
}

private fun formatAge(sinceEpochSec: Long): String {
    val secs = (System.currentTimeMillis() / 1000 - sinceEpochSec).coerceAtLeast(0)
    return when {
        secs < 60 -> "${secs} 秒"
        secs < 3600 -> "${secs / 60} 分钟"
        secs < 86400 -> "${secs / 3600} 小时 ${(secs % 3600) / 60} 分钟"
        else -> "${secs / 86400} 天 ${(secs % 86400) / 3600} 小时"
    }
}

/** Shown instead of a Termux-only page while the Ubuntu chroot is the phone's runtime. */
@Composable
fun TermuxOnlyNotice(title: String, cardBg: Color, cardBorder: BorderStroke, note: String? = null, onOpenEnvironment: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        ChrootSection(
            "$title 依赖 Agclio 的内置环境",
            "此手机当前运行的是 Ubuntu chroot。$title 仍使用 Agclio 内置环境的工具，因此暂时在此处不可用。",
            DsRoundedIcons.About, AppColors.warning, cardBg, cardBorder
        ) {
            if (note != null) ChrootNote(note, AppColors.info)
            Spacer(Modifier.height(8.dp))
            DsButton(text = "智能体运行位置", kind = DsButtonKind.SECONDARY, onClick = onOpenEnvironment)
        }
    }
}
