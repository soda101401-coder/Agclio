package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.agent.acp.AcpLoginSpec
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.agent.acp.AcpNativeAccountReceipt
import ai.antigem.data.agent.acp.AcpNativeSignInMethod
import ai.antigem.data.agent.acp.discoverNativeSignIn
import ai.antigem.data.agent.acp.signInNative
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.DarkWorkspaceTheme
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    backend: AcpSessionFacade,
    onDismiss: () -> Unit,
    onConfigureEnv: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    var operation by remember(provider.id) { mutableStateOf<Job?>(null) }
    var busy by remember(provider.id) { mutableStateOf(false) }
    var error by remember(provider.id) { mutableStateOf<String?>(null) }
    var terminal by remember(provider.id) { mutableStateOf<LocalPtySession?>(null) }
    var nativeAccount by remember(provider.id, runtime.identity) { mutableStateOf<AcpNativeAccountReceipt?>(null) }
    var nativeLoading by remember(provider.id, runtime.identity) { mutableStateOf(false) }

    val canNative = runtime.isInstalled && runtime.supportsStdio && !AuthPreferences.currentRemoteMode
    fun nativeSignIn(method: AcpNativeSignInMethod? = null) {
        if (busy || !canNative) return
        error = null
        busy = true
        nativeLoading = true
        operation = scope.launch {
            try {
                if (method != null) {
                    val selected = nativeAccount ?: return@launch
                    nativeAccount = backend.signInNative(selected, method)
                } else {
                    val discovered = backend.discoverNativeSignIn(provider)
                    nativeAccount = discovered
                    // This is the user's explicit sign-in click, never a screen-open side effect.
                    if (discovered.state !in setOf("authenticated", "not_required")) {
                        discovered.methods.singleOrNull()?.let { nativeAccount = backend.signInNative(discovered, it) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.agclio_acp_dialog_connect_failed, provider.name)
            } finally {
                busy = false
                nativeLoading = false
            }
        }
    }

    val canTerminal = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio &&
        !AuthPreferences.currentRemoteMode &&
        runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX)

    fun openTerminalLogin() {
        operation?.cancel()
        busy = true
        error = null
        operation = scope.launch {
            try {
                val selected = RuntimeEnvironments.current(context)
                val launch = backend.buildTerminalLoginLaunch(provider, selected)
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
            val statusSummary = when (native?.state) {
                "authenticated" -> native?.accountLabel ?: stringResource(R.string.agclio_acp_providers_signed_in)
                "not_required" -> stringResource(R.string.agclio_acp_dialog_native_login_not_required)
                "unauthenticated" -> stringResource(R.string.agclio_acp_providers_signed_out)
                else -> if (native?.accepted == true) stringResource(R.string.agclio_acp_dialog_native_login_accepted)
                    else if (configuredEnvKeys.isNotEmpty()) configuredEnvKeys.joinToString(", ")
                    else stringResource(R.string.agclio_acp_providers_login_unreported)
            }
            SettingsContentCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = statusSummary,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val envSubtitle = when {
                configuredEnvKeys.isNotEmpty() -> configuredEnvKeys.joinToString(" · ")
                loginPlan.expectedEnvKeys.isNotEmpty() -> loginPlan.expectedEnvKeys.joinToString(" / ")
                else -> null
            }
            val rows = buildList {
                if (!busy && canNative && native?.state !in setOf("authenticated", "not_required")) {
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
                if (!busy && canTerminal) {
                    add(
                        AcpRowAction(
                            title = context.getString(R.string.agclio_acp_dialog_terminal_manual),
                            subtitle = loginPlan.displayCommand.takeIf { it.isNotBlank() },
                            icon = DsRoundedIcons.Terminal,
                            onClick = ::openTerminalLogin,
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
        error?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }
    }

    terminal?.let { session ->
        fun closeTerminal() {
            session.close()
            terminal = null
            nativeAccount = null
            backend.onTerminalLoginFinished()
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
                        text = stringResource(R.string.agclio_acp_dialog_return),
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
