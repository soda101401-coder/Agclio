package com.agclio.ui.agents

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpSessionFacade
import com.agclio.data.agent.acp.AcpLoginSpec
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.data.agent.acp.AcpNativeAccountReceipt
import com.agclio.data.agent.acp.AcpNativeSignInMethod
import com.agclio.data.agent.acp.AcpCliAuthStatus
import com.agclio.data.agent.acp.discoverNativeSignIn
import com.agclio.data.agent.acp.probeCliAuthStatus
import com.agclio.data.agent.acp.signInNative
import com.agclio.data.local.LinuxBrowserBridge
import com.agclio.data.local.LocalPtySession
import com.agclio.ui.cloud.OnAppResume
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.settings.AutoOpenAgentSignIn
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.RuntimeEnvironmentType
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.DarkWorkspaceTheme
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.components.LocalTerminalContent
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.settings.SettingsSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsSpacedColumn

@Composable
internal fun AcpDeleteProviderDialog(
    provider: AcpProvider,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isManaged = !provider.managedInstallDir.isNullOrBlank()
    DsConfirmDialog(
        title = stringResource(if (isManaged) R.string.agclio_acp_dialog_uninstall_title else R.string.agclio_acp_dialog_remove_title, provider.name),
        message = stringResource(if (isManaged) R.string.agclio_acp_dialog_uninstall_detail else R.string.agclio_acp_dialog_remove_detail),
        confirmLabel = stringResource(if (isManaged) R.string.agclio_acp_providers_uninstall_remove else R.string.agclio_acp_providers_remove),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** Account settings are independent of the installed registry launch definition.
 * Do not edit provider IDs, launch commands, paths, or MCP registration here.
 */
internal fun acpAccountEnvironmentUpdate(provider: AcpProvider, input: String): AcpProvider? {
    val lines = input.lineSequence().filter(String::isNotBlank).toList()
    if (!lines.all { '=' in it && it.substringBefore('=').matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }) return null
    val overrides = lines.associate { it.substringBefore('=') to it.substringAfter('=') }
    return provider.copy(
        environment = overrides,
        usesAgyAccount = provider.usesAgyAccount && overrides == provider.environment,
    )
}

@Composable
internal fun AcpAccountEnvironmentDialog(
    provider: AcpProvider,
    onSave: (AcpProvider) -> Unit,
    onDismiss: () -> Unit,
) {
    val invalidFormat = stringResource(R.string.agclio_acp_dialog_env_format)
    DsInputDialog(
        title = stringResource(R.string.agclio_acp_dialog_api_environment),
        initialValue = provider.environment.entries.joinToString("\n") { "${it.key}=${it.value}" },
        confirmLabel = stringResource(R.string.agclio_acp_dialog_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onDismiss = onDismiss,
        onConfirm = { input -> acpAccountEnvironmentUpdate(provider, input)?.let(onSave) },
        validator = { input -> if (acpAccountEnvironmentUpdate(provider, input) == null) invalidFormat else null },
        placeholder = "NAME=value",
        supportingText = invalidFormat,
        singleLine = false,
        label = stringResource(R.string.agclio_acp_dialog_environment),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AcpAccountDialog(
    provider: AcpProvider,
    backend: AcpSessionFacade,
    onDismiss: () -> Unit,
    onConfigureEnv: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val authCatalog by RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val catalogAuth = remember(authCatalog, provider.id) {
        RustBridgeControlStore.currentAcpProviderAuth(authCatalog, provider.id)
    }
    var operation by remember(provider.id) { mutableStateOf<Job?>(null) }
    var busy by remember(provider.id) { mutableStateOf(false) }
    var signingIn by remember(provider.id) { mutableStateOf(false) }
    var error by remember(provider.id) { mutableStateOf<String?>(null) }
    var terminal by remember(provider.id) { mutableStateOf<LocalPtySession?>(null) }
    var nativeAccount by remember(provider.id, runtime.identity) { mutableStateOf<AcpNativeAccountReceipt?>(null) }
    var cliProbe by remember(provider.id, runtime.identity) { mutableStateOf<AcpCliAuthStatus?>(null) }
    var nativeLoading by remember(provider.id, runtime.identity) { mutableStateOf(false) }
    var returnedFromTerminal by remember(provider.id, runtime.identity) { mutableStateOf(false) }
    var loginAttempt by remember(provider.id) { mutableStateOf<String?>(null) }
    var loginUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var bridgeOpenedUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var pendingResumeRefresh by remember(provider.id, runtime.identity) { mutableStateOf(false) }

    val canNative = runtime.isInstalled && runtime.supportsStdio && !AuthPreferences.currentRemoteMode

    LaunchedEffect(provider.id, runtime.identity) {
        cliProbe = runCatching { backend.probeCliAuthStatus(provider, hostOnly = true) }.getOrNull()
    }

    LaunchedEffect(provider.id, signingIn, terminal != null) {
        if (!signingIn && terminal == null) return@LaunchedEffect
        LinuxBrowserBridge.openEvents.collect { event ->
            loginUrl = event.url
            if (event.openedByBridge) {
                bridgeOpenedUrl = event.url
            }
        }
    }

    AutoOpenAgentSignIn(
        attempt = loginAttempt,
        url = loginUrl,
        enabled = signingIn && (bridgeOpenedUrl == null || bridgeOpenedUrl != loginUrl),
    )

    fun nativeSignIn(
        method: AcpNativeSignInMethod? = null,
        checkOnly: Boolean = false,
        forceRestart: Boolean = false,
    ) {
        if (busy || !canNative) return
        error = null
        busy = true
        nativeLoading = true
        signingIn = !checkOnly
        if (!checkOnly) {
            loginAttempt = UUID.randomUUID().toString()
            loginUrl = null
            bridgeOpenedUrl = null
        }
        operation = scope.launch {
            try {
                if (method != null) {
                    val selected = nativeAccount ?: return@launch
                    nativeAccount = backend.signInNative(selected, method)
                } else {
                    val discovered = backend.discoverNativeSignIn(provider, forceRestart = forceRestart)
                    nativeAccount = discovered
                    // This is the user's explicit sign-in click, never a screen-open side effect.
                    if (!checkOnly && discovered.state !in setOf("authenticated", "not_required")) {
                        discovered.methods.singleOrNull()?.let { nativeAccount = backend.signInNative(discovered, it) }
                    }
                }
                cliProbe = runCatching { backend.probeCliAuthStatus(provider, hostOnly = false) }.getOrNull()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.agclio_acp_dialog_connect_failed, provider.name)
                cliProbe = runCatching { backend.probeCliAuthStatus(provider, hostOnly = true) }.getOrNull()
            } finally {
                busy = false
                nativeLoading = false
                signingIn = false
            }
        }
    }

    OnAppResume {
        if (terminal == null && (signingIn || loginUrl != null || nativeAccount?.accepted == true || returnedFromTerminal)) {
            pendingResumeRefresh = true
        } else if (terminal == null && !busy) {
            scope.launch {
                cliProbe = runCatching { backend.probeCliAuthStatus(provider, hostOnly = true) }.getOrNull()
            }
        }
    }

    LaunchedEffect(pendingResumeRefresh, busy, terminal) {
        if (pendingResumeRefresh && !busy && terminal == null) {
            pendingResumeRefresh = false
            cliProbe = runCatching { backend.probeCliAuthStatus(provider, hostOnly = false) }.getOrNull()
            if (canNative) {
                nativeSignIn(checkOnly = true, forceRestart = true)
            }
        }
    }

    val canTerminal = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio &&
        !AuthPreferences.currentRemoteMode &&
        runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX)

    fun openTerminalLogin(overrideArgs: List<String>? = null) {
        operation?.cancel()
        busy = true
        error = null
        operation = scope.launch {
            try {
                val selected = RuntimeEnvironments.current(context)
                val launch = backend.buildTerminalLoginLaunch(provider, selected, overrideArgs)
                val sessionId = "acp-login-${provider.id}-${UUID.randomUUID()}"
                val workdir = provider.directory.takeIf { it.startsWith("/") }
                    ?: selected.projectsPath.takeIf { it.startsWith("/") }
                    ?: selected.homePath
                terminal = LocalTerminalManager.openDedicatedSession(
                    context = context.applicationContext,
                    id = sessionId,
                    title = context.getString(R.string.agclio_acp_dialog_terminal_title, provider.name),
                    tmuxSessionName = sessionId,
                    workingDirectory = workdir,
                    command = launch.command,
                    localRuntime = selected,
                    environment = launch.environment,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.agclio_acp_dialog_connect_failed, provider.name)
            } finally {
                busy = false
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            operation?.cancel()
            terminal?.close()
        }
    }

    val verLine = listOfNotNull(provider.version?.takeIf { it.isNotBlank() }?.let { "v$it" }, "ACP").joinToString(" · ")

    SettingsSheet(
        title = stringResource(R.string.agclio_acp_dialog_account_title, provider.name),
        subtitle = verLine,
        leading = {
            AcpAgentIcon(
                registryId = provider.registryId,
                name = provider.name,
                iconUrl = provider.iconUrl,
            )
        },
        onDismiss = {
            operation?.cancel()
            terminal?.close()
            onDismiss()
        },
    ) {
        DsSpacedColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalSpacing = AgclioDesign.spacing.md
        ) {
            DsExpandableContent(expanded = busy) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsLoadingRow(stringResource(if (nativeLoading) R.string.main_ui_checking_sign_in
                        else R.string.agclio_acp_dialog_terminal_start))
                    loginUrl?.let { url ->
                        DsButton(
                            text = stringResource(R.string.chat_screen_open_browser),
                            kind = DsButtonKind.PRIMARY,
                            leadingIcon = DsRoundedIcons.External,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { runCatching { uriHandler.openUri(url) } }
                        )
                        DsButton(
                            text = stringResource(R.string.agent_browser_copy_url),
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                clipboard.setText(AnnotatedString(url))
                                AppToastHelper.showToast(
                                    context.getString(R.string.agent_browser_url_copied),
                                    ChatToastType.SUCCESS,
                                )
                            }
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        kind = DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { operation?.cancel() }
                    )
                }
            }
            val loginPlan = remember(provider.id, provider.registryId, provider.command) {
                AcpLoginSpec.resolveTerminalLoginPlan(provider)
            }
            val configuredEnvKeys = remember(provider.id, provider.environment, loginPlan) {
                AcpLoginSpec.configuredAuthEnvKeys(provider)
            }
            val native = nativeAccount?.takeIf { it.target.isCurrent() }
            val signedInStates = setOf("authenticated", "not_required")
            val effectiveState = when {
                native?.state != null -> native.state
                cliProbe?.state in signedInStates -> cliProbe?.state
                else -> catalogAuth?.state ?: cliProbe?.state
            }
            val effectiveLabel = when {
                native?.state != null -> native.accountLabel ?: cliProbe?.accountLabel ?: catalogAuth?.accountLabel
                cliProbe?.state in signedInStates -> cliProbe?.accountLabel ?: catalogAuth?.accountLabel
                else -> catalogAuth?.accountLabel ?: cliProbe?.accountLabel
            }
            val statusSummary = when (effectiveState) {
                "authenticated" -> effectiveLabel ?: stringResource(R.string.agclio_acp_providers_signed_in)
                "not_required" -> stringResource(R.string.agclio_acp_dialog_native_login_not_required)
                "unauthenticated" -> stringResource(R.string.agclio_acp_providers_signed_out)
                else -> if (native?.accepted == true) stringResource(R.string.agclio_acp_dialog_native_login_accepted)
                    else if (configuredEnvKeys.isNotEmpty()) configuredEnvKeys.joinToString(", ")
                    else stringResource(R.string.agclio_acp_providers_login_unreported)
            }
            DsSectionFooter(statusSummary)
            val envSubtitle = when {
                configuredEnvKeys.isNotEmpty() -> configuredEnvKeys.joinToString(" · ")
                loginPlan.expectedEnvKeys.isNotEmpty() -> loginPlan.expectedEnvKeys.joinToString(" / ")
                else -> null
            }
            val rows = buildList {
                if (!busy && canNative && effectiveState !in setOf("authenticated", "not_required")) {
                    if (native != null && native.methods.size > 1) {
                        for (method in native.methods) add(AcpRowAction(
                            title = method.name,
                            subtitle = method.description,
                            icon = DsRoundedIcons.Key,
                            onClick = { nativeSignIn(method) },
                        ))
                    } else if (native == null || native.methods.isNotEmpty()) {
                        add(AcpRowAction(
                            title = context.getString(R.string.agclio_chat_shell_sign_in),
                            subtitle = null,
                            icon = DsRoundedIcons.Key,
                            onClick = { nativeSignIn() },
                        ))
                    }
                }
                if (!busy && canNative && (returnedFromTerminal || native?.accepted == true || loginUrl != null || effectiveState != null)) {
                    add(AcpRowAction(
                        title = context.getString(R.string.agclio_acp_dialog_refresh),
                        icon = DsRoundedIcons.Refresh,
                        onClick = { nativeSignIn(checkOnly = true, forceRestart = true) },
                    ))
                }
                if (!busy && canTerminal) {
                    val protocolTerminals = native?.terminalMethods.orEmpty()
                    if (protocolTerminals.isNotEmpty() && effectiveState !in setOf("authenticated", "not_required")) {
                        for (tm in protocolTerminals) {
                            add(
                                AcpRowAction(
                                    title = tm.name,
                                    subtitle = tm.description ?: tm.args.takeIf { it.isNotEmpty() }?.joinToString(" "),
                                    icon = DsRoundedIcons.Terminal,
                                    onClick = { openTerminalLogin(tm.args.takeIf { it.isNotEmpty() }) },
                                )
                            )
                        }
                    }
                    add(
                        AcpRowAction(
                            title = context.getString(R.string.agclio_acp_dialog_terminal_manual),
                            subtitle = loginPlan.displayCommand.takeIf { it.isNotBlank() },
                            icon = DsRoundedIcons.Terminal,
                            onClick = { openTerminalLogin(null) },
                        )
                    )
                }
                add(
                    AcpRowAction(
                        title = context.getString(R.string.agclio_acp_dialog_api_environment),
                        subtitle = envSubtitle,
                        icon = DsRoundedIcons.Key,
                        onClick = onConfigureEnv,
                    )
                )
            }
            DsSettingsGroup(rows.size, dividerStartIndent = 54.dp) { i ->
                val item = rows[i]
                DsSettingsRow(
                    title = item.title,
                    subtitle = item.subtitle,
                    icon = item.icon,
                    showChevron = true,
                    enabled = item.enabled,
                    onClick = item.onClick,
                )
            }
        }
        error?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }
    }

    terminal?.let { session ->
        fun closeTerminal() {
            session.close()
            terminal = null
            nativeAccount = null
            loginUrl = null
            bridgeOpenedUrl = null
            returnedFromTerminal = true
            backend.onTerminalLoginFinished(provider.id)
            if (canNative) {
                nativeSignIn(checkOnly = true, forceRestart = true)
            } else {
                scope.launch {
                    cliProbe = runCatching { backend.probeCliAuthStatus(provider, hostOnly = false) }.getOrNull()
                }
            }
        }
        AcpTerminalLoginDialog(
            session = session,
            returnButtonLabel = stringResource(R.string.agclio_acp_dialog_verify_return),
            onClose = ::closeTerminal,
        )
    }
}

@Composable
internal fun AcpTerminalLoginDialog(
    session: LocalPtySession,
    returnButtonLabel: String,
    onClose: () -> Unit,
) {
    DarkWorkspaceTheme {
        DsFullScreenDialog(
            onDismissRequest = onClose,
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
                        onClose = onClose,
                        customSession = session,
                        showFloatingPill = false,
                        backgroundColor = AppColors.current.terminalBg,
                        focusScreenMode = null,
                    )
                }
                DsButton(
                    text = returnButtonLabel,
                    onClick = onClose,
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
