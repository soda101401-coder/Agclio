package ai.antigem.ui.agents

import android.app.Application
import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerManager.AgyHubPreviewPhase
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.local.SharedTools
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.DarkWorkspaceTheme
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.CliIssueSummary
import ai.antigem.ui.settings.ComponentTransferProgress
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class AgyAccountRowItem(
    val title: String,
    val subtitle: String? = null,
    val icon: ImageVector? = null,
    val leading: (@Composable () -> Unit)? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val showChevron: Boolean = false,
    val onClick: (() -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyAcpAccountPage(embedded: Boolean = false, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val backend = remember(context) { AcpSessionFacade.get(context.applicationContext as Application) }
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { LocalCliJobs.observeJob(runtime.id, "agy") }.collectAsStateWithLifecycle(initialValue = null)
    val installJob = selectedJob?.takeIf { it.runtimeId == runtime.id }
    val installing = installJob?.running == true
    val managedInstall = RuntimeEnvironments.supportsManagedAgy(context, runtime)
    val hubStatuses by LocalServerManager.agyHubStatuses.collectAsStateWithLifecycle()
    val hub = hubStatuses[runtime.id]
    var cliStatus by remember(runtime.identity) { mutableStateOf<SharedTools.EnvToolStatus?>(null) }
    val cliAvailable = cliStatus?.installed
    val observedAccount by backend.agyAcpAccount.collectAsStateWithLifecycle()
    val account = observedAccount?.takeIf { it.runtimeId == runtime.id && cliAvailable == true && !AuthPreferences.currentRemoteMode }
    var operation by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf(false) }
    var loginAttempt by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var alternateLogin by remember(runtime.id) { mutableStateOf(false) }
    var terminal by remember { mutableStateOf<LocalPtySession?>(null) }
    var terminalOperation by remember { mutableStateOf<String?>(null) }
    val loginUrl by backend.agyLoginUrl.collectAsStateWithLifecycle()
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
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                failure = if (login) context.getString(R.string.agclio_agy_account_timeout)
                else timeout.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.agclio_agy_account_probe_failed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val detail = error.message?.takeIf { it.isNotBlank() }
                failure = when {
                    login && error.cause is kotlinx.coroutines.TimeoutCancellationException -> context.getString(R.string.agclio_agy_account_timeout)
                    detail != null -> detail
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

    fun refresh(liveAuth: Boolean = false) = run {
        val selected = RuntimeEnvironments.current(context)
        if (!selected.isInstalled || !selected.supportsStdio || AuthPreferences.currentRemoteMode) {
            cliStatus = null
            failure = context.getString(R.string.agclio_agy_account_runtime_unavailable)
            return@run
        }
        cliStatus = null
        val receipt = SharedTools.inspectSelectedCli(context, selected, "agy")
        if (RuntimeEnvironments.current(context).identity != selected.identity) return@run
        cliStatus = receipt
        if (receipt?.installed == true) backend.probeAgyAccount(targetRuntimeId = selected.id, atRest = !liveAuth)
    }

    OnAppResume { if (!installing) refresh() }
    val environmentStates by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val executorRevision by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val environmentPhase = RuntimeEnvironments.independentDistro(runtime)?.let { environmentStates[it]?.phase }
    LaunchedEffect(runtime.identity, environmentPhase, executorRevision, runtime.isInstalled, installing, installJob?.inventoryRevision) {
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
            runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX && cliStatus?.compatible == true
        val preferTerminal = canTerminal && !canBrowser
        val useTerminal = if (canTerminal && canBrowser && alternateLogin) !preferTerminal else preferTerminal
        val signedIn = account?.state == "authenticated"
        val canLogin = !busy && !installing && cliAvailable == true && terminal == null &&
            !AuthPreferences.currentRemoteMode && (canBrowser || canTerminal)
        val needsLogin = account?.state == "unauthenticated"
        val showLoginActions = !signedIn && !busy && terminal == null && cliAvailable == true &&
            (needsLogin || canBrowser || canEnterprise || canTerminal)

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
                                    check(runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX)
                                    val selected = runtime
                                    val installed = SharedTools.inspectSelectedCli(context, selected, "agy")
                                    val bin = requireNotNull(installed?.takeIf { it.installed && it.compatible }?.path) {
                                        "AGY executable is not available in the selected environment"
                                    }
                                    check(RuntimeEnvironments.current(context).identity == selected.identity)
                                    val token = backend.prepareAgyTerminalLogin()
                                    try {
                                        val id = "agy-login-" + UUID.randomUUID()
                                        val profile = AgentPersistentStorage.activeProfile(context.applicationContext)
                                        val guestEnv = AgentPersistentStorage.guestAgentEnvironment(
                                            context.applicationContext,
                                            selected,
                                            profile,
                                        )
                                        terminal = ai.antigem.data.local.LocalTerminalManager.openDedicatedSession(
                                            context = context.applicationContext,
                                            id = id,
                                            title = context.getString(R.string.agclio_agy_account_terminal_title),
                                            tmuxSessionName = id,
                                            workingDirectory = selected.homePath,
                                            command = RuntimeEnvironments.nativeCliPtyCommand(selected, bin, listOf("acp", "--login")),
                                            localRuntime = selected,
                                            environment = guestEnv,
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
        (failure ?: account?.verificationError)?.let { detail ->
            CliIssueSummary(
                summary = stringResource(
                    if (detail == account?.verificationError) R.string.agclio_agy_account_unconfirmed
                    else R.string.agclio_agy_account_failed
                ),
                detail = detail
            )
        }

        // 2. Consolidated CLI & Version metadata section below Account
        val selectedVersion = cliStatus?.version.takeUnless { installing }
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
                        showChevron = true,
                        onClick = {
                            run { releases = LocalCliJobs.installedReleases(context, "agy") }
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
        installJob?.let { job ->
            if (!job.running && job.exitCode != 0 && job.exitCode != 130) {
                CliIssueSummary(stringResource(R.string.agclio_agy_account_install_error), job.log)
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
    if (managedInstall && !installing && terminal == null && confirmVersion == null) {
        releases?.let { inventory ->
            DsSelectionSheet(
                title = stringResource(R.string.agclio_agy_account_versions),
                items = inventory.releases,
                selectedItem = inventory.releases.firstOrNull { it.version == inventory.active },
                itemLabel = { it.version },
                itemSubtitle = { android.text.format.Formatter.formatFileSize(context, it.bytes) },
                itemKey = { it.version },
                emptyTitle = stringResource(R.string.agclio_agy_account_versions_empty),
                searchPlaceholder = stringResource(R.string.agclio_settings_picker_search),
                clearSearchDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                onSelect = { release ->
                    if (!busy && release.version != inventory.active) confirmVersion = release.version
                },
                onDismiss = { if (confirmVersion == null) releases = null }
            )
        }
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
                        cliStatus = SharedTools.inspectSelectedCli(context, runtime, "agy")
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
            refresh(liveAuth = true)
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
