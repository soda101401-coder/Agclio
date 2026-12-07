package ai.antigem.ui.agents

import android.app.Application
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsSubPage
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
internal fun AgyAcpAccountEntry() {
    var open by remember { mutableStateOf(false) }
    DsSettingsGroup(1) {
        DsSettingsRow(title = "AGY 账号（ACP）",
            leading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) },
            showChevron = true, onClick = { open = true })
    }
    if (open) AgyAcpAccountPage { open = false }
}

@Composable
internal fun AgyAcpAccountPage(embedded: Boolean = false, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { LocalCliJobs.observeJob(runtime.id, "agy") }.collectAsState(initial = null)
    val installJob = selectedJob?.takeIf { it.runtimeId == runtime.id }
    val installing = installJob?.running == true
    val managedInstall = RuntimeEnvironments.supportsManagedAgy(context, runtime)
    val observedHub by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsState()
    val hub = observedHub.takeIf { it.runtimeId == runtime.id }
        ?: ai.antigem.data.local.LocalServerManager.AgyHubPreviewStatus()
    var cliAvailable by remember(runtime.id) { mutableStateOf<Boolean?>(null) }
    val observedAccount by backend.agyAcpAccount.collectAsState()
    val account = observedAccount?.takeIf { it.runtimeId == runtime.id && cliAvailable == true && !AuthPreferences.currentRemoteMode }
    var operation by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf(false) }
    var loginAttempt by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var alternateLogin by remember(runtime.id) { mutableStateOf(false) }
    var historyResult by remember(runtime.id, account?.email) { mutableStateOf<String?>(null) }
    var terminal by remember { mutableStateOf<LocalPtySession?>(null) }
    var terminalOperation by remember { mutableStateOf<String?>(null) }
    val loginUrl by backend.agyLoginUrl.collectAsState()
    var confirmLogout by remember { mutableStateOf(false) }
    var releases by remember(runtime.id) { mutableStateOf<SharedToolInventory?>(null) }
    var confirmVersion by remember(runtime.id) { mutableStateOf<String?>(null) }
    var showQuotaTerminal by remember { mutableStateOf(false) }
    AutoOpenAgentSignIn(loginAttempt, loginUrl, enabled = signingIn)

    fun run(login: Boolean = false, action: suspend () -> Unit) {
        if (busy || terminal != null || installing) return
        busy = true
        signingIn = login
        loginAttempt = if (login) UUID.randomUUID().toString() else null
        failure = null
        val runtimeId = runtime.id
        operation = scope.launch {
            try {
                action()
                if (RuntimeEnvironments.current(context).id != runtimeId) {
                    failure = "运行环境已切换，请重新检查"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = when {
                    login && error.cause is kotlinx.coroutines.TimeoutCancellationException -> "AGY 授权等待超时，请重新登录或使用终端验证码登录。"
                    login -> "登录未完成。可以重试，或使用终端验证码登录。"
                    else -> "无法确认 AGY 状态，请检查当前运行环境、CLI 版本和网络。"
                }
            } finally {
                busy = false
                signingIn = false
                loginAttempt = null
            }
        }
    }

    fun refresh() = run {
        val selected = RuntimeEnvironments.current(context)
        if (!selected.isInstalled || !selected.supportsStdio || AuthPreferences.currentRemoteMode) {
            cliAvailable = null
            failure = "当前运行环境不可用，请先安装或选择支持 Rust 执行的环境。"
            return@run
        }
        cliAvailable = withContext(Dispatchers.IO) {
            try {
                RuntimeEnvironments.resolveManagedCli(selected, "agy") ?: selected.resolveExecutable("agy", selected.homePath)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.IOException) {
                false
            }
        }
        if (cliAvailable == true) backend.probeAgyAccount(targetRuntimeId = selected.id)
    }

    LaunchedEffect(runtime.id, runtime.isInstalled, installing, installJob?.exitCode) {
        releases = null
        confirmVersion = null
        operation?.cancel()
        operation?.join()
        terminal?.close()
        terminal = null
        terminalOperation?.let(backend::finishAgyTerminalLogin)
        terminalOperation = null
        if (!installing) refresh()
    }
    LaunchedEffect(signingIn, loginUrl) {
        val url = loginUrl?.takeIf { signingIn && it.isNotBlank() } ?: return@LaunchedEffect
        openAgentSignInBrowser(context, url)
    }
    DisposableEffect(Unit) {
        onDispose {
            operation?.cancel()
            terminal?.close()
            terminalOperation?.let(backend::finishAgyTerminalLogin)
        }
    }

    val accountContent: @Composable ColumnScope.() -> Unit = {
        DsSettingsGroup(2) { index ->
            if (index == 0) DsSettingsRow(title = "登录状态", trailingText = when {
                account?.verifiedSession == true -> "已验证连接"
                account?.state == "authenticated" -> "已登录"
                account?.state == "unauthenticated" -> "未登录"
                else -> "待验证"
            })
            else DsSettingsRow(title = "CLI", trailingText = when {
                installing -> "下载中"
                cliAvailable == false -> "当前环境未安装"
                cliAvailable == true -> account?.version ?: "已安装"
                else -> "待检查"
            })
        }
        account?.email?.let { email ->
            DsSettingsGroup(1) { DsSettingsRow(title = "当前账户", trailingText = email) }
        }
        if (managedInstall) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = if (installing) "取消下载" else if (cliAvailable == true) "更新 AGY CLI" else "安装 AGY CLI",
                    icon = if (installing) DsRoundedIcons.Stop else DsRoundedIcons.Download,
                    enabled = !busy && terminal == null && !showQuotaTerminal && (installing || cliAvailable != null),
                    destructive = installing,
                    onClick = {
                        if (installing) LocalCliJobs.cancel(runtime.id, "agy")
                        else if (LocalCliJobs.start(context, "agy", if (cliAvailable == true) "update" else "install", runtime.identity) == null)
                            failure = "已有组件任务正在进行，请稍后重试。"
                    })
            }
        }
        if (managedInstall && !installing) {
            val selected = releases?.active ?: ai.antigem.ui.settings.managedCliVersion("agy", runtime.id, installJob?.inventoryRevision ?: 0L)
            DsSettingsGroup(2) { index ->
                if (index == 0) DsSettingsRow(title = "已选 CLI 版本", trailingText = selected ?: "未安装")
                else DsSettingsRow(title = "Hub 绑定版本", trailingText = hub.componentVersion ?: "未确认",
                    subtitle = hub.lsVersion?.let { "语言服务 $it" } ?: "运行状态：${hub.phase.name}")
            }
            if (installJob?.activationPending == true || (hub.selected && selected != null && hub.componentVersion != selected)) {
                DsHintBanner(text = "已选版本与运行绑定尚未确认一致。结束 AGY 任务后应用已选版本。", tone = DsStatusTone.WARNING)
                DsSettingsGroup(1) {
                    DsSettingsRow(title = "应用已选版本", subtitle = "结束 AGY 任务后重新绑定 Hub / ACP",
                        enabled = !busy && terminal == null && !showQuotaTerminal,
                        onClick = { run {
                            backend.applySelectedAgyRelease(runtime.identity,
                                startIfStopped = installJob?.let { it.kind == "install" && it.activationPending } == true)
                            LocalCliJobs.markAgyActivationApplied(runtime.id)
                            backend.probeAgyAccount(targetRuntimeId = runtime.id)
                        } })
                }
            }
            DsSettingsGroup(1) {
                DsSettingsRow(title = "管理已安装 CLI 版本", subtitle = "切换已校验的本地版本，不清除账户或历史",
                    icon = DsRoundedIcons.Settings, enabled = !busy && terminal == null && !showQuotaTerminal,
                    showChevron = true, onClick = {
                        run { releases = LocalCliJobs.installedReleases(context, "agy") }
                    })
            }
            releases?.let { inventory ->
                if (inventory.releases.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Download,
                    title = "没有可切换的 AGY 版本", kind = DsEmptyStateKind.INLINE)
                else DsSettingsGroup(inventory.releases.size) { index ->
                    val release = inventory.releases[index]
                    val selected = release.version == inventory.active
                    DsSettingsRow(title = release.version, subtitle = if (selected) "当前选中" else "${release.bytes / (1024 * 1024)} MB",
                        icon = DsRoundedIcons.Download, enabled = !selected && !busy && terminal == null && !showQuotaTerminal,
                        showChevron = !selected, onClick = { confirmVersion = release.version })
                }
            }
        }
        if (installing) {
            val downloaded = installJob?.downloadedBytes
            val total = installJob?.totalBytes
            val extracting = installJob?.extracting == true
            val fraction = if (downloaded != null && total != null && total > 0L && !extracting) {
                (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            } else null
            when {
                extracting -> DsIndeterminateProgress("正在校验并解压 AGY CLI…", modifier = Modifier.fillMaxWidth())
                fraction != null && downloaded != null && total != null -> DsProgress(
                    progress = fraction,
                    label = "正在下载 AGY CLI · ${(fraction * 100).toInt()}%（${android.text.format.Formatter.formatFileSize(context, downloaded)} / ${android.text.format.Formatter.formatFileSize(context, total)}）",
                    modifier = Modifier.fillMaxWidth()
                )
                downloaded != null -> DsIndeterminateProgress(
                    "已下载 ${android.text.format.Formatter.formatFileSize(context, downloaded)}",
                    modifier = Modifier.fillMaxWidth()
                )
                else -> DsIndeterminateProgress("正在安装 AGY CLI…", modifier = Modifier.fillMaxWidth())
            }
        }
        installJob?.let { job ->
            if (!job.running && job.exitCode != 0 && job.exitCode != 130) {
                DsHintBanner(text = job.log.takeLast(512).ifBlank { "AGY 安装失败，请重试。" }, tone = DsStatusTone.DANGER)
            }
        }
        if (busy) {
            DsLoadingRow(label = if (signingIn) "请在浏览器中完成 Google 授权" else "正在检查 AGY")
            if (signingIn && loginUrl != null) {
                DsButton(text = "打开 Google 授权页面", onClick = {
                    loginUrl?.let { openAgentSignInBrowser(context, it) }
                }, kind = DsButtonKind.SECONDARY)
            }
            DsButton(text = "取消", kind = DsButtonKind.TEXT, onClick = { operation?.cancel() })
        }
        (failure ?: account?.verificationError)?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        val canBrowser = account?.offersGoogleLogin == true && runtime.supportsStdio
        val canEnterprise = account?.offersEnterpriseLogin == true && runtime.supportsStdio
        val canTerminal = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio &&
            runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX)
        val preferTerminal = canTerminal && !canBrowser
        val useTerminal = if (canTerminal && canBrowser && alternateLogin) !preferTerminal else preferTerminal
        val signedIn = account?.state == "authenticated"
        val canLogin = !busy && !installing && cliAvailable == true && terminal == null &&
            !AuthPreferences.currentRemoteMode && (canBrowser || canTerminal)
        val needsLogin = account?.state == "unauthenticated"
        if (!signedIn && !busy && terminal == null && cliAvailable == true &&
            (needsLogin || canBrowser || canEnterprise)) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = if (needsLogin) "登录" else "手动登录（可选）", icon = DsRoundedIcons.Login,
                    subtitle = if (useTerminal) "终端验证码" else "Google 授权",
                    enabled = canLogin, showChevron = true,
                    onClick = {
                        if (useTerminal) {
                                run {
                                    check(!AuthPreferences.currentRemoteMode)
                                    check(runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX))
                                    val selected = runtime
                                    val bin = withContext(Dispatchers.IO) {
                                        RuntimeEnvironments.resolveManagedCli(selected, "agy") ?: selected.resolveExecutable("agy", selected.homePath)
                                    }
                                    check(RuntimeEnvironments.current(context).id == selected.id)
                                    val token = backend.prepareAgyTerminalLogin()
                                    try {
                                        val id = "agy-login-" + UUID.randomUUID()
                                        terminal = ai.antigem.data.local.LocalTerminalManager.openDedicatedSession(
                                            context = context.applicationContext,
                                            id = id,
                                            title = "AGY 登录",
                                            tmuxSessionName = id,
                                            workingDirectory = selected.homePath,
                                            command = RuntimeEnvironments.nativeCliPtyCommand(selected, bin, listOf("acp", "--login")),
                                            localRuntime = selected,
                                        )
                                        terminalOperation = token
                                    } catch (failure: Exception) {
                                        backend.finishAgyTerminalLogin(token)
                                        throw failure
                                    }
                                }
                        } else {
                            run(login = true) {
                                val result = backend.signInAgy()
                                if (result.state != "authenticated")
                                    failure = result.verificationError ?: "CLI 尚未返回已登录状态。"
                            }
                        }
                    })
            }
            if (canEnterprise) {
                DsSettingsGroup(1) {
                    DsSettingsRow(title = "Gemini Enterprise 登录", icon = DsRoundedIcons.Login,
                        subtitle = "使用 CLI 声明的企业账号授权方式",
                        enabled = !busy && !installing && !AuthPreferences.currentRemoteMode,
                        showChevron = true,
                        onClick = {
                            run(login = true) {
                                val result = backend.signInAgy("oauth-business")
                                if (result.state != "authenticated")
                                    failure = result.verificationError ?: "CLI 尚未返回已登录状态。"
                            }
                        })
                }
            }
            if (canBrowser && canTerminal) {
                DsButton(text = if (useTerminal) "改用浏览器授权" else "改用终端验证码",
                    kind = DsButtonKind.TEXT, enabled = canLogin,
                    onClick = { alternateLogin = !alternateLogin })
            }
        }
        if (!busy && terminal == null && cliAvailable == true) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = "刷新登录状态", icon = DsRoundedIcons.Refresh,
                    enabled = !installing, showChevron = true, onClick = { refresh() })
            }
        }
        if (cliAvailable == true && (signedIn || canTerminal)) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = "AGY 官方终端",
                    subtitle = if (signedIn) "原生历史 /resume · 额度 /usage、/credits" else "检查或完成原生 CLI 登录",
                    icon = DsRoundedIcons.Terminal, enabled = !busy && terminal == null && !installing,
                    onClick = { showQuotaTerminal = true })
            }
        }
        if (cliAvailable == true && signedIn) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = "同步 CLI 历史会话",
                    enabled = !busy && !installing && terminal == null,
                    showChevron = true, onClick = {
                        run {
                            historyResult = null
                            try {
                                val result = backend.syncAgyNativeHistory()
                                historyResult = "新增 ${result.imported} 个，已有 ${result.existing} 个，跳过 ${result.skipped} 个。请在历史对话中打开。"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                historyResult = failure.message ?: "无法同步 CLI 历史会话。"
                            }
                        }
                    })
            }
            historyResult?.let { DsHintBanner(text = it) }
        }
        if (account?.canLogout == true && account?.state != "unauthenticated") {
            DsSettingsGroup(1) {
                DsSettingsRow(title = "退出登录", icon = DsRoundedIcons.Logout,
                    enabled = !busy && !installing && terminal == null && !showQuotaTerminal, destructive = true, onClick = { confirmLogout = true })
            }
        }
        DsHintBanner(text = "使用官方 AGY CLI 认证，凭据由 AGY 管理。登录状态查询不会创建会话。")
    }
    if (embedded) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp), content = accountContent)
    } else {
        SettingsSubPage(title = "AGY 账号", onBack = onBack,
            titleLeading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) }, content = accountContent)
    }
    if (showQuotaTerminal) ai.antigem.ui.components.NativeCliTerminalDialog(
        agent = ai.antigem.domain.model.AgentKind.AGY, conversationId = null, workingDir = null,
        isFrontendTurnActive = false, onStopFrontendTurn = {}, onDismissAndRefresh = {
            showQuotaTerminal = false
            refresh()
        })
    confirmVersion?.let { version ->
        DsConfirmDialog(title = "切换 AGY CLI", message = "将 $version 导入当前环境。已有会话继续使用原进程。",
            confirmLabel = "切换", dismissLabel = "取消", confirmEnabled = !busy && !installing && terminal == null && !showQuotaTerminal,
            onConfirm = {
                confirmVersion = null
                run {
                    try {
                        LocalCliJobs.selectInstalledVersion(context, "agy", version, runtime.identity)
                        releases = LocalCliJobs.installedReleases(context, "agy")
                        backend.probeAgyAccount(targetRuntimeId = runtime.id)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        releases = null
                        failure = e.message ?: "版本切换失败，请重新检查。"
                    }
                }
            }, onDismiss = { confirmVersion = null })
    }
    if (confirmLogout) {
        DsConfirmDialog(title = "退出 AGY 登录", message = "退出当前运行环境中的 AGY 账户。",
            confirmLabel = "退出登录", dismissLabel = "取消", destructive = true,
            confirmEnabled = !busy && !installing && terminal == null && !showQuotaTerminal, onConfirm = {
                confirmLogout = false
                run { backend.signOutAgy() }
            }, onDismiss = { confirmLogout = false })
    }
    terminal?.let { session ->
        fun closeTerminal() {
            session.close()
            terminal = null
            terminalOperation?.let(backend::finishAgyTerminalLogin)
            terminalOperation = null
            refresh()
        }
        DsContentDialog(
            onDismiss = ::closeTerminal,
            modifier = Modifier.fillMaxSize(),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LocalTerminalContent(onClose = { closeTerminal() }, customSession = session,
                        showFloatingPill = false, focusScreenMode = null)
                }
                DsButton(text = "返回并验证登录", onClick = { closeTerminal() },
                    modifier = Modifier.fillMaxWidth().padding(12.dp), kind = DsButtonKind.PRIMARY)
            }
        }
    }
}
