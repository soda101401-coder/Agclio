package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LinuxBrowserBridge
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.DarkWorkspaceTheme
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSpacedColumn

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

@Composable
internal fun AcpEditProviderDialog(
    custom: AcpProvider,
    expandAdvanced: Boolean,
    onSave: (AcpProvider) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(custom.id) { mutableStateOf(custom.name) }
    var commandLine by remember(custom.id) { mutableStateOf(formatAcpCommandLine(custom.command)) }
    var directory by remember(custom.id) { mutableStateOf(custom.directory) }
    var environment by remember(custom.id) { mutableStateOf(custom.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
    var mcp by remember(custom.id) { mutableStateOf(custom.mcpServers.takeIf { it.isNotEmpty() }?.toString().orEmpty()) }
    var showAdvanced by remember(custom.id, expandAdvanced) {
        mutableStateOf(expandAdvanced || custom.directory.isNotBlank() || custom.environment.isNotEmpty() || custom.mcpServers.isNotEmpty())
    }
    val parsedCommand = remember(commandLine) { parseAcpCommandLine(commandLine) }
    val servers = if (mcp.isBlank()) JsonArray(emptyList()) else runCatching { Json.parseToJsonElement(mcp) as? JsonArray }.getOrNull()
    val lines = environment.lineSequence().filter(String::isNotBlank).toList()
    val valid = servers != null && servers.all { it is JsonObject } && name.isNotBlank() && !parsedCommand.isNullOrEmpty() && parsedCommand.first().isNotBlank() &&
        (directory.isBlank() || directory.startsWith("/")) &&
        lines.all { it.substringBefore('=').matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '=' in it }
    SettingsSheet(
        title = stringResource(R.string.agclio_acp_dialog_custom_provider),
        onDismiss = onDismiss,
        scrollContent = true,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.agclio_acp_dialog_save),
                onSecondary = onDismiss,
                onPrimary = {
                    val command = parsedCommand ?: return@DsActionPair
                    val overrides = lines.associate { it.substringBefore('=') to it.substringAfter('=') }
                    onSave(
                        custom.copy(
                            name = name.trim(),
                            command = command,
                            directory = directory.trim(),
                            environment = overrides,
                            usesAgyAccount = custom.usesAgyAccount && command == custom.command && overrides == custom.environment,
                            mcpServers = servers ?: JsonArray(emptyList()),
                        )
                    )
                },
                primaryEnabled = valid,
                modifier = Modifier.fillMaxWidth()
            )
        }
    ) {
        DsSpacedColumn(
            verticalSpacing = 8.dp,
        ) {
            DsTextField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(R.string.agclio_acp_dialog_name),
                modifier = Modifier.fillMaxWidth(),
                placeholder = "Gemini CLI",
                colors = dsTextFieldColors(dsGroupedCardColor())
            )
            DsTextField(
                value = commandLine,
                onValueChange = { commandLine = it },
                label = stringResource(R.string.agclio_acp_dialog_command),
                isError = parsedCommand == null,
                supportingText = if (parsedCommand == null) stringResource(R.string.acp_invalid_command_format) else null,
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "gemini --acp",
                colors = dsTextFieldColors(dsGroupedCardColor())
            )
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_acp_dialog_advanced),
                    icon = DsRoundedIcons.Settings,
                    expanded = showAdvanced,
                    onClick = { showAdvanced = !showAdvanced }
                )
            }
            DsExpandableContent(expanded = showAdvanced) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsTextField(value = directory, onValueChange = { directory = it }, label = stringResource(R.string.agclio_acp_dialog_working_directory), modifier = Modifier.fillMaxWidth(), placeholder = "/sdcard/Projects", colors = dsTextFieldColors(dsGroupedCardColor()))
                    DsTextField(value = environment, onValueChange = { environment = it }, label = stringResource(R.string.agclio_acp_dialog_environment), singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "NAME=value", supportingText = stringResource(R.string.agclio_acp_dialog_env_format), colors = dsTextFieldColors(dsGroupedCardColor()))
                    DsTextField(value = mcp, onValueChange = { mcp = it }, label = stringResource(R.string.agclio_acp_dialog_mcp), singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "[{\"name\":\"fs\",\"command\":\"...\"}]", supportingText = stringResource(R.string.agclio_acp_dialog_mcp_format), colors = dsTextFieldColors(dsGroupedCardColor()))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AcpAccountDialog(
    provider: AcpProvider,
    backend: AcpChatBackend,
    onDismiss: () -> Unit,
    onConfigureEnv: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    var probe by remember(provider.id, runtime.id) { mutableStateOf(backend.cachedProbe(runtime.id, provider.id)) }
    var operation by remember(provider.id) { mutableStateOf<Job?>(null) }
    var busy by remember(provider.id) { mutableStateOf(probe == null) }
    var signingIn by remember(provider.id) { mutableStateOf(false) }
    var pendingResumeRefresh by remember(provider.id, runtime.id) { mutableStateOf(false) }
    var loginAttempt by remember(provider.id) { mutableStateOf<String?>(null) }
    var busyLabel by remember(provider.id) { mutableStateOf(R.string.agclio_acp_dialog_checking) }
    var busyMethod by remember(provider.id) { mutableStateOf<String?>(null) }
    var error by remember(provider.id) { mutableStateOf<String?>(null) }
    var loginUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var bridgeOpenedUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var terminal by remember(provider.id) { mutableStateOf<LocalPtySession?>(null) }

    val canTerminal = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio &&
        !AuthPreferences.currentRemoteMode &&
        runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX)

    LaunchedEffect(provider.id, signingIn) {
        if (!signingIn) return@LaunchedEffect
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

    fun launchAction(
        label: Int,
        methodName: String? = null,
        isSignIn: Boolean = false,
        block: suspend () -> Unit,
    ) {
        operation?.cancel()
        busy = true
        signingIn = isSignIn
        loginAttempt = if (isSignIn) UUID.randomUUID().toString() else null
        busyLabel = label
        busyMethod = methodName
        error = null
        if (isSignIn) {
            loginUrl = null
            bridgeOpenedUrl = null
        }
        operation = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.agclio_acp_dialog_connect_failed, provider.name)
            } finally {
                busy = false
                signingIn = false
                loginAttempt = null
            }
        }
    }

    fun refreshProbe(forceHandshake: Boolean = true) {
        launchAction(R.string.agclio_acp_dialog_checking) {
            probe = if (forceHandshake) backend.probe(provider) else backend.refreshProviderAuth(provider)
        }
    }

    fun openTerminalLogin(method: AcpChatBackend.AuthMethod?) = launchAction(R.string.agclio_acp_dialog_terminal_start) {
        val selected = RuntimeEnvironments.current(context)
        val cmd = backend.buildTerminalLoginCommand(selected, provider, method)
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
            command = cmd,
            localRuntime = selected,
        )
    }

    LaunchedEffect(provider.id, runtime.id) {
        refreshProbe(forceHandshake = probe == null)
    }
    OnAppResume {
        if (terminal == null) pendingResumeRefresh = true
    }
    LaunchedEffect(pendingResumeRefresh, busy, terminal) {
        if (pendingResumeRefresh && !busy && terminal == null) {
            pendingResumeRefresh = false
            refreshProbe(forceHandshake = false)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            operation?.cancel()
            terminal?.close()
        }
    }

    val verLine = probe?.let { p ->
        listOfNotNull(p.version?.let { "v$it" }, "ACP v${p.protocol}").joinToString(" · ")
    } ?: "ACP"

    val busyText = busyMethod?.let { stringResource(busyLabel, it) } ?: stringResource(busyLabel)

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
        val info = probe
        val isAuthed = info?.authState.equals("authenticated", ignoreCase = true)
        val isUnauthed = info?.authState.equals("unauthenticated", ignoreCase = true)
        val accountPhase = when {
            busy && signingIn -> 0
            busy && info == null -> 1
            info != null -> 2
            else -> 3
        }

        // Slot 1: Live auth status
        DsMorphingContent(
            targetState = accountPhase,
            modifier = Modifier.fillMaxWidth(),
            label = "acp_account_dialog_state"
        ) { phase ->
            DsSpacedColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalSpacing = AgclioDesign.spacing.md
            ) {
        when (phase) {
            0 -> {
                DsLoadingRow(busyText)
                DsExpandableContent(expanded = loginUrl != null) {
                    DsSettingsGroup(2) { idx ->
                        when (idx) {
                            0 -> DsSettingsRow(
                                title = stringResource(R.string.agclio_acp_dialog_browser_open),
                                icon = DsRoundedIcons.External,
                                showChevron = true,
                                onClick = { loginUrl?.let { openAgentSignInBrowser(context, it) } },
                            )
                            else -> DsSettingsRow(
                                title = stringResource(R.string.agclio_acp_dialog_copy_link),
                                icon = DsRoundedIcons.Copy,
                                showChevron = true,
                                onClick = {
                                    loginUrl?.let { url ->
                                        context.getSystemService(android.content.ClipboardManager::class.java)
                                            ?.setPrimaryClip(android.content.ClipData.newPlainText("ACP login URL", url))
                                    }
                                },
                            )
                        }
                    }
                }
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { operation?.cancel() }
                )
            }
            1 -> {
                DsLoadingRow(busyText)
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { operation?.cancel() }
                )
            }
            2 -> if (info != null) {
                DsExpandableContent(expanded = busy) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsLoadingRow(busyText)
                        DsButton(
                            text = stringResource(R.string.accounts_ui_cancel),
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { operation?.cancel() }
                        )
                    }
                }
            val stateText = when {
                isAuthed -> listOfNotNull(stringResource(R.string.agclio_acp_providers_signed_in), info.accountLabel).joinToString(" · ")
                isUnauthed -> stringResource(R.string.agclio_acp_providers_signed_out)
                info.offersLogin -> stringResource(R.string.agclio_acp_providers_login_unknown)
                else -> stringResource(R.string.agclio_acp_providers_login_unreported)
            }
            SettingsContentCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (isAuthed || isUnauthed) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (isAuthed) QuotaGreen else MaterialTheme.colorScheme.error)
                        )
                    }
                    Text(
                        text = stateText,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = when {
                            isAuthed -> QuotaGreen
                            isUnauthed -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            val browserMethods = info.authMethods.filter { it.type == "agent" }
            val terminalMethods = if (canTerminal) info.authMethods.filter { it.type == "terminal" } else emptyList()
            val primaryBrowser = browserMethods.firstOrNull()?.takeIf { !isAuthed }

            // Single primary CTA allowed in unauthenticated state (Slot 1)
            if (primaryBrowser != null) {
                DsButton(
                    text = stringResource(R.string.agclio_acp_dialog_browser_method, primaryBrowser.name),
                    kind = DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        launchAction(
                            label = R.string.agclio_acp_dialog_browser_progress,
                            methodName = primaryBrowser.name,
                            isSignIn = true,
                        ) {
                            probe = backend.signInProvider(provider, primaryBrowser.id) { url ->
                                scope.launch { loginUrl = url }
                            }
                            pendingResumeRefresh = !probe?.authState.equals("authenticated", ignoreCase = true)
                        }
                    }
                )
            }

            // Slot 2: All secondary auth, browser, terminal, env, and re-probe actions as unified rows
            val extraBrowserMethods = if (primaryBrowser != null) browserMethods.drop(1) else browserMethods
            val rows = buildList {
                extraBrowserMethods.forEach { method ->
                    add(
                        AcpRowAction(
                            title = context.getString(R.string.agclio_acp_dialog_browser_method, method.name),
                            subtitle = method.description.takeIf { it.isNotBlank() },
                            icon = DsRoundedIcons.External,
                            onClick = {
                                launchAction(
                                    label = R.string.agclio_acp_dialog_browser_progress,
                                    methodName = method.name,
                                    isSignIn = true,
                                ) {
                                    probe = backend.signInProvider(provider, method.id) { url ->
                                        scope.launch { loginUrl = url }
                                    }
                                    pendingResumeRefresh = !probe?.authState.equals("authenticated", ignoreCase = true)
                                }
                            },
                        )
                    )
                }
                terminalMethods.forEach { method ->
                    add(
                        AcpRowAction(
                            title = context.getString(R.string.agclio_acp_dialog_terminal_method, method.name),
                            subtitle = method.description.takeIf { it.isNotBlank() },
                            icon = DsRoundedIcons.Terminal,
                            onClick = { openTerminalLogin(method) },
                        )
                    )
                }
                if (!busy && loginUrl != null) {
                    add(
                        AcpRowAction(
                            title = context.getString(R.string.agclio_acp_dialog_reopen_browser),
                            icon = DsRoundedIcons.External,
                            onClick = { loginUrl?.let { openAgentSignInBrowser(context, it) } },
                        )
                    )
                }
                if (!busy && canTerminal) {
                    add(
                        AcpRowAction(
                            title = context.getString(R.string.agclio_acp_dialog_terminal_manual),
                            icon = DsRoundedIcons.Terminal,
                            onClick = { openTerminalLogin(null) },
                        )
                    )
                }
                add(
                    AcpRowAction(
                        title = context.getString(R.string.agclio_acp_dialog_api_environment),
                        icon = DsRoundedIcons.Key,
                        onClick = onConfigureEnv,
                    )
                )
                add(
                    AcpRowAction(
                        title = context.getString(R.string.agclio_acp_dialog_refresh),
                        icon = DsRoundedIcons.Refresh,
                        enabled = !busy && terminal == null,
                        onClick = { refreshProbe() },
                    )
                )
            }
            if (rows.isNotEmpty()) {
                DsSettingsGroup(rows.size) { i ->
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
            }
            else -> {
                DsSettingsGroup(2) { idx ->
                    when (idx) {
                        0 -> DsSettingsRow(
                            title = context.getString(R.string.agclio_acp_dialog_api_environment),
                            icon = DsRoundedIcons.Key,
                            showChevron = true,
                            onClick = onConfigureEnv,
                        )
                        else -> DsSettingsRow(
                            title = context.getString(R.string.agclio_acp_dialog_refresh),
                            icon = DsRoundedIcons.Refresh,
                            showChevron = true,
                            enabled = terminal == null,
                            onClick = { refreshProbe() },
                        )
                    }
                }
            }
        }
            }
        }

        error?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }

        // Slot 5: Danger Zone anchored at bottom
        var confirmSignOut by remember { mutableStateOf(false) }
        if (!signingIn && info?.canLogout == true && isAuthed) {
            DsDangerRow(
                label = stringResource(R.string.agclio_acp_dialog_sign_out),
                icon = DsRoundedIcons.Logout,
                onClick = { confirmSignOut = true },
            )
        }
        if (confirmSignOut) {
            DsConfirmDialog(
                title = stringResource(R.string.agclio_acp_dialog_sign_out_title),
                message = stringResource(R.string.agclio_acp_dialog_sign_out_detail),
                confirmLabel = stringResource(R.string.agclio_acp_dialog_sign_out),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onDismiss = { confirmSignOut = false },
                onConfirm = {
                    confirmSignOut = false
                    launchAction(R.string.agclio_acp_dialog_signing_out) {
                        probe = backend.signOutProvider(provider)
                    }
                }
            )
        }
    }

    terminal?.let { session ->
        fun closeTerminal() {
            session.close()
            terminal = null
            refreshProbe(forceHandshake = false)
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
                            onClose = ::closeTerminal,
                            customSession = session,
                            showFloatingPill = false,
                            backgroundColor = AppColors.current.terminalBg,
                            focusScreenMode = null,
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.agclio_acp_dialog_verify_return),
                        onClick = ::closeTerminal,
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
