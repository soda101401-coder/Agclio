package ai.antigem.ui.agents

import android.app.Application
import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerManager.AgyHubPreviewPhase
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.DarkWorkspaceTheme
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.ComponentTransferProgress
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private data class AgyAccountRowItem(
    val title: String,
    val subtitle: String? = null,
    val icon: ImageVector? = null,
    val leading: (@Composable () -> Unit)? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val showChevron: Boolean = false,
    val expanded: Boolean? = null,
    val onClick: (() -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyAcpAccountPage(embedded: Boolean = false, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val backend = remember(context) { AcpSessionFacade.get(context.applicationContext as Application) }
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { LocalCliJobs.observeJob(runtime.id, "agy") }.collectAsState(initial = null)
    val installJob = selectedJob?.takeIf { it.runtimeId == runtime.id }
    val installing = installJob?.running == true
    val managedInstall = RuntimeEnvironments.supportsManagedAgy(context, runtime)
    val hubStatuses by LocalServerManager.agyHubStatuses.collectAsState()
    val hub = hubStatuses[runtime.id]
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
                    failure = context.getString(R.string.agclio_agy_account_runtime_changed)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = when {
                    login && error.cause is kotlinx.coroutines.TimeoutCancellationException -> context.getString(R.string.agclio_agy_account_timeout)
                    login -> context.getString(R.string.agclio_agy_account_incomplete)
                    else -> context.getString(R.string.agclio_agy_account_probe_failed)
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
            failure = context.getString(R.string.agclio_agy_account_runtime_unavailable)
            return@run
        }
        cliAvailable = null
        cliAvailable = RuntimeEnvironments.hasCli(selected, "agy")
        if (cliAvailable == true) backend.probeAgyAccount(targetRuntimeId = selected.id)
    }

    OnAppResume { if (!installing) refresh() }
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
    DisposableEffect(Unit) {
        onDispose {
            operation?.cancel()
            terminal?.close()
            terminalOperation?.let(backend::finishAgyTerminalLogin)
        }
    }

    val accountContent: @Composable ColumnScope.() -> Unit = {
        val statusText = when {
            account?.verifiedSession == true -> stringResource(R.string.agclio_agy_account_verified)
            account?.state == "authenticated" -> stringResource(R.string.agclio_acp_providers_signed_in)
            account?.state == "unauthenticated" -> stringResource(R.string.agclio_acp_providers_signed_out)
            else -> stringResource(R.string.agclio_agy_account_unverified)
        }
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
        val showLoginActions = !signedIn && !busy && terminal == null && cliAvailable == true &&
            (needsLogin || canBrowser || canEnterprise)

        // 1. Account & Login at the very top
        DsSectionHeader(stringResource(R.string.accounts_ui_accounts))
        val accountRows = buildList {
            val accountEmail = account?.email?.takeIf { it.isNotBlank() }
            add(
                AgyAccountRowItem(
                    title = accountEmail ?: stringResource(R.string.agclio_agy_account_status),
                    subtitle = statusText,
                    icon = if (signedIn || accountEmail != null) null else DsRoundedIcons.Account,
                    leading = if (signedIn || accountEmail != null) {
                        {
                            AccountAvatar(
                                email = accountEmail.orEmpty(),
                                displayName = accountEmail.orEmpty().ifBlank { "AGY" },
                                size = 32.dp,
                                showVerifiedBadge = signedIn,
                            )
                        }
                    } else null,
                )
            )
            if (showLoginActions) {
                add(
                    AgyAccountRowItem(
                        title = stringResource(if (needsLogin) R.string.agclio_agy_account_sign_in else R.string.agclio_agy_account_manual_sign_in),
                        subtitle = stringResource(if (useTerminal) R.string.agclio_agy_account_terminal_code else R.string.agclio_agy_account_google_auth),
                        icon = DsRoundedIcons.Login,
                        enabled = canLogin,
                        showChevron = true,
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
                                            title = context.getString(R.string.agclio_agy_account_terminal_title),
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
                                        failure = result.verificationError ?: context.getString(R.string.agclio_agy_account_unconfirmed)
                                }
                            }
                        }
                    )
                )
                if (canEnterprise) {
                    add(
                        AgyAccountRowItem(
                            title = stringResource(R.string.agclio_agy_account_enterprise),
                            icon = DsRoundedIcons.Login,
                            enabled = !busy && !installing && !AuthPreferences.currentRemoteMode,
                            showChevron = true,
                            onClick = {
                                run(login = true) {
                                    val result = backend.signInAgy("oauth-business")
                                    if (result.state != "authenticated")
                                        failure = result.verificationError ?: context.getString(R.string.agclio_agy_account_unconfirmed)
                                }
                            }
                        )
                    )
                }
            }
            if (cliAvailable == true && signedIn) {
                add(
                    AgyAccountRowItem(
                        title = stringResource(R.string.agclio_agy_account_sync),
                        icon = DsRoundedIcons.Refresh,
                        enabled = !busy && !installing && terminal == null,
                        showChevron = true,
                        onClick = {
                            run {
                                historyResult = null
                                try {
                                    val result = backend.syncAgyNativeHistory()
                                    historyResult = context.getString(R.string.agclio_agy_account_sync_result, result.imported, result.existing, result.skipped)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    historyResult = failure.message ?: context.getString(R.string.agclio_agy_account_sync_failed)
                                }
                            }
                        }
                    )
                )
            }
        }
        DsSettingsGroup(accountRows.size) { index ->
            val row = accountRows[index]
            DsSettingsRow(
                title = row.title,
                subtitle = row.subtitle,
                icon = row.icon,
                leading = row.leading,
                enabled = row.enabled,
                destructive = row.destructive,
                showChevron = row.showChevron,
                expanded = row.expanded,
                onClick = row.onClick,
            )
        }
        if (showLoginActions && canBrowser && canTerminal) {
            DsButton(
                text = stringResource(if (useTerminal) R.string.agclio_agy_account_switch_browser else R.string.agclio_agy_account_switch_terminal),
                kind = DsButtonKind.TEXT,
                enabled = canLogin,
                onClick = { alternateLogin = !alternateLogin }
            )
        }
        if (busy) {
            DsLoadingRow(label = when {
                signingIn && loginUrl == null -> stringResource(R.string.agclio_agy_account_google_opening)
                signingIn -> stringResource(R.string.agclio_agy_account_google_finish)
                else -> stringResource(R.string.agclio_agy_account_checking)
            })
            if (signingIn && loginUrl != null) {
                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                    primaryLabel = stringResource(R.string.agclio_agy_account_google_open),
                    onSecondary = { operation?.cancel() },
                    onPrimary = { loginUrl?.let { openAgentSignInBrowser(context, it) } },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { operation?.cancel() }
                )
            }
        }
        (failure ?: account?.verificationError)?.let {
            if (it == account?.verificationError) ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.agclio_agy_account_unconfirmed), it)
            else DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        }
        historyResult?.let { DsHintBanner(text = it) }

        // 2. Consolidated CLI & Version metadata section below Account
        val selectedVersion = if (managedInstall && !installing) {
            releases?.active ?: ai.antigem.ui.settings.managedCliVersion("agy", runtime.id, installJob?.inventoryRevision ?: 0L)
        } else null
        val hubPhaseText = when (hub?.phase) {
            AgyHubPreviewPhase.READY -> hub?.lsVersion?.let { stringResource(R.string.agclio_agy_account_service_version, it) }
                ?: stringResource(R.string.agclio_agy_account_running)
            AgyHubPreviewPhase.STARTING -> stringResource(R.string.agclio_agy_account_starting)
            AgyHubPreviewPhase.STOPPED -> stringResource(R.string.agclio_agy_account_stopped)
            AgyHubPreviewPhase.FAILED -> stringResource(R.string.agclio_agy_account_failed)
            AgyHubPreviewPhase.UNREACHABLE -> stringResource(R.string.agclio_hub_controls_connection_unconfirmed)
            AgyHubPreviewPhase.EXITED -> stringResource(R.string.agclio_hub_controls_exited)
            null -> null
        }
        val pendingActivation = managedInstall && !installing &&
            (installJob?.activationPending == true || (hub?.selected == true && selectedVersion != null && hub.componentVersion != selectedVersion))
        val cliStatusSummary = when {
            installing -> stringResource(R.string.agclio_agy_account_downloading)
            cliAvailable == false -> stringResource(R.string.agclio_agy_account_not_installed)
            cliAvailable == true -> listOfNotNull(
                selectedVersion ?: account?.version ?: stringResource(R.string.agclio_agy_account_installed),
                if (managedInstall) hubPhaseText else null,
            ).joinToString(" · ")
            else -> stringResource(R.string.agclio_agy_account_unchecked)
        }

        DsSectionHeader("CLI")
        val cliRows = buildList {
            add(
                AgyAccountRowItem(
                    title = "CLI",
                    subtitle = cliStatusSummary,
                    icon = DsRoundedIcons.Terminal,
                )
            )
            if (managedInstall) {
                add(
                    AgyAccountRowItem(
                        title = stringResource(when {
                            installing -> R.string.shared_tools_working
                            cliAvailable == true -> R.string.agclio_agy_account_update_cli
                            else -> R.string.agclio_agy_account_install_cli
                        }),
                        icon = DsRoundedIcons.Download,
                        enabled = !busy && terminal == null && !installing && cliAvailable != null,
                        onClick = {
                            if (!installing && LocalCliJobs.start(context, "agy", if (cliAvailable == true) "update" else "install", runtime.identity) == null)
                                failure = context.getString(R.string.agclio_agy_account_job_busy)
                        }
                    )
                )
            }
            if (pendingActivation) {
                add(
                    AgyAccountRowItem(
                        title = stringResource(R.string.agclio_agy_account_apply_version),
                        icon = DsRoundedIcons.Refresh,
                        enabled = !busy && terminal == null,
                        onClick = {
                            run {
                                backend.applySelectedAgyRelease(
                                    runtime.identity,
                                    startIfStopped = installJob?.let { it.kind == "install" && it.activationPending } == true
                                )
                                LocalCliJobs.markAgyActivationApplied(runtime.id)
                                backend.probeAgyAccount(targetRuntimeId = runtime.id)
                            }
                        }
                    )
                )
            }
            if (managedInstall && !installing) {
                add(
                    AgyAccountRowItem(
                        title = stringResource(R.string.agclio_agy_account_versions),
                        subtitle = hub?.componentVersion?.takeIf { it != selectedVersion }?.let {
                            "${stringResource(R.string.agclio_agy_account_running_version)}: $it"
                        },
                        icon = DsRoundedIcons.Settings,
                        enabled = !busy && terminal == null,
                        expanded = releases != null,
                        onClick = {
                            if (releases != null) releases = null else run {
                                releases = LocalCliJobs.installedReleases(context, "agy")
                            }
                        }
                    )
                )
            }
        }
        DsSettingsGroup(cliRows.size) { index ->
            val row = cliRows[index]
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = row.title,
                    subtitle = row.subtitle,
                    icon = row.icon,
                    enabled = row.enabled,
                    destructive = row.destructive,
                    showChevron = row.showChevron,
                    expanded = row.expanded,
                    onClick = row.onClick,
                )
                if (installing && index == 1) {
                    ComponentTransferProgress(
                        label = stringResource(R.string.component_transfer_installing_named, "AGY CLI"),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg)
                            .padding(bottom = AgclioDesign.spacing.md),
                        downloaded = installJob?.downloadedBytes,
                        total = installJob?.totalBytes,
                        processingLabel = if (installJob?.extracting == true) stringResource(R.string.component_transfer_unpacking) else null,
                    )
                }
            }
        }
        if (pendingActivation) {
            DsHintBanner(text = stringResource(R.string.agclio_agy_account_pending_restart), tone = DsStatusTone.WARNING)
        }
        if (managedInstall && !installing) {
            releases?.let { inventory ->
                if (inventory.releases.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Download,
                    title = stringResource(R.string.agclio_agy_account_versions_empty), kind = DsEmptyStateKind.INLINE)
                else DsSettingsGroup(inventory.releases.size) { index ->
                    val release = inventory.releases[index]
                    val selected = release.version == inventory.active
                    DsSettingsRow(title = release.version, subtitle = "${release.bytes / (1024 * 1024)} MB",
                        icon = DsRoundedIcons.Download, enabled = !selected && !busy && terminal == null,
                        showChevron = false,
                        trailing = { if (selected) Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface) else Spacer(Modifier.size(24.dp)) },
                        onClick = { confirmVersion = release.version })
                }
            }
        }
        installJob?.let { job ->
            if (!job.running && job.exitCode != 0 && job.exitCode != 130) {
                ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.agclio_agy_account_install_error), job.log)
            }
        }

        // 3. Danger Zone at bottom
        if (account?.canLogout == true && account?.state != "unauthenticated") {
            DsDangerRow(
                label = stringResource(R.string.agclio_acp_dialog_sign_out),
                icon = DsRoundedIcons.Logout,
                enabled = !busy && !installing && terminal == null,
                onClick = { confirmLogout = true },
            )
        }
        SettingsSectionFooter(stringResource(R.string.agclio_agy_account_footer))
    }
    if (embedded) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp), content = accountContent)
    } else {
        SettingsSubPage(title = stringResource(R.string.agclio_agy_account_title), onBack = onBack,
            titleLeading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) }, content = accountContent)
    }
    confirmVersion?.let { version ->
        DsConfirmDialog(title = stringResource(R.string.agclio_agy_account_switch_version), message = stringResource(R.string.agclio_agy_account_switch_version_text, version),
            confirmLabel = stringResource(R.string.agclio_agy_account_switch), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !busy && !installing && terminal == null,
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
                        failure = e.message ?: context.getString(R.string.agclio_agy_account_switch_failed)
                    }
                }
            }, onDismiss = { confirmVersion = null })
    }
    if (confirmLogout) {
        DsConfirmDialog(title = stringResource(R.string.agclio_agy_account_sign_out_title), message = stringResource(R.string.agclio_agy_account_sign_out_detail),
            confirmLabel = stringResource(R.string.agclio_acp_dialog_sign_out), dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = true,
            confirmEnabled = !busy && !installing && terminal == null, onConfirm = {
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
        DarkWorkspaceTheme {
            DsFullScreenDialog(
                onDismissRequest = ::closeTerminal,
                systemBarSurfaceColor = AppColors.current.terminalBg,
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(AppColors.current.terminalBg)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        LocalTerminalContent(
                            onClose = { closeTerminal() },
                            customSession = session,
                            showFloatingPill = false,
                            backgroundColor = AppColors.current.terminalBg,
                            focusScreenMode = null,
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.agclio_acp_dialog_verify_return),
                        onClick = { closeTerminal() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                            .padding(12.dp),
                        kind = DsButtonKind.PRIMARY,
                    )
                }
            }
        }
    }
}
