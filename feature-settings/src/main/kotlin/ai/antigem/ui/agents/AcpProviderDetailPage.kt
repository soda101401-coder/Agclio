package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpAgentInstaller
import ai.antigem.data.agent.acp.AcpCatalogEntry
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpInstallState
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.LocalAppNavigator
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private data class AcpDetailRowItem(
    val title: String,
    val subtitle: String? = null,
    val icon: ImageVector,
    val enabled: Boolean = true,
    val showChevron: Boolean = true,
    val onClick: () -> Unit,
)

@Composable
internal fun AcpProviderDetailPage(
    provider: AcpProvider,
    catalogEntry: AcpCatalogEntry?,
    runningSessions: Int,
    installState: AcpInstallState?,
    cachedProbe: AcpChatBackend.Probe?,
    currentRuntime: RuntimeEnvironment,
    preferences: AcpPreferences,
    backend: AcpChatBackend,
    onBack: () -> Unit,
    onOpenAccount: (AcpProvider) -> Unit,
    onEdit: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    val navigator = LocalAppNavigator.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val busy = installState?.running == true
    val hasUpdate = catalogEntry != null &&
        catalogEntry.version.isNotBlank() &&
        !provider.version.isNullOrBlank() &&
        catalogEntry.version != provider.version
    var probing by remember(provider.id) { mutableStateOf(false) }
    var probeMessage by remember(provider.id) { mutableStateOf<String?>(null) }
    var probeError by remember(provider.id) { mutableStateOf<String?>(null) }
    var showDiagnostics by remember(provider.id) { mutableStateOf(false) }

    val authSummary = when {
        cachedProbe?.authState.equals("authenticated", ignoreCase = true) ->
            cachedProbe?.accountLabel?.let { stringResource(R.string.agclio_acp_providers_signed_in_as, it) }
                ?: stringResource(R.string.agclio_acp_providers_signed_in)
        cachedProbe?.authState.equals("unauthenticated", ignoreCase = true) -> stringResource(R.string.agclio_acp_providers_signed_out)
        cachedProbe?.offersLogin == true -> stringResource(R.string.agclio_acp_providers_login_unknown)
        else -> stringResource(R.string.agclio_acp_providers_login_unreported)
    }
    val installLabel = stringResource(if (provider.managedInstallDir != null) R.string.agclio_acp_providers_managed else R.string.agclio_acp_catalog_local_cli)
    val activeSessions = runningSessions.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.agclio_acp_providers_active_sessions, it, it)
    }
    val versionSummary = buildList {
        when {
            hasUpdate && catalogEntry != null -> add("v${provider.version} → v${catalogEntry.version}")
            !provider.version.isNullOrBlank() -> add("v${provider.version}")
        }
        add(installLabel)
    }.joinToString(" · ")

    val sessions by backend.sessions.collectAsState()
    val init = remember(sessions, provider.id) {
        sessions.values
            .filter { it.transcript.provider.id == provider.id }
            .sortedByDescending { it.connected }
            .firstNotNullOfOrNull { it.transcript.initialization }
    }
    val capabilitySummary = formatAcpCapabilitiesSummary(init)
    val nativeInteractiveCmd = remember(provider.id, provider.registryId, provider.command) {
        acpNativeInteractiveCommand(provider)
    }
    val nativeDiagnosticCmd = nativeInteractiveCmd + " --version"
    val showNativeCliTools = nativeInteractiveCmd.isNotBlank() &&
        !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
    val activeWorkdir = currentRuntime.projectsPath.takeIf { it.startsWith("/") } ?: currentRuntime.homePath

    fun launchNativeTerminal(command: String, title: String) {
        if (busy || command.isBlank() || ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
            ai.antigem.data.local.RuntimeEnvironments.current(context).id != currentRuntime.id) return
        LocalTerminalManager.createNewSession(
            context = context.applicationContext,
            workingDir = activeWorkdir,
            initialCommand = command,
            sessionTitle = title,
        )
        onBack() // Remove the provider dialog window before showing the terminal route.
        navigator.navigateTo(AppRoute.Terminal)
    }

    SettingsSubPage(
        title = provider.name,
        onBack = onBack,
    ) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_acp_detail_enable),
                leading = {
                    AcpAgentIcon(
                        registryId = provider.registryId,
                        name = provider.name,
                        iconUrl = provider.iconUrl ?: catalogEntry?.iconUrl,
                    )
                },
                trailing = {
                    DsSwitch(
                        checked = provider.enabled,
                        onCheckedChange = { preferences.save(provider.copy(enabled = it)) },
                    )
                },
                onClick = { preferences.save(provider.copy(enabled = !provider.enabled)) },
            )
        }
        if (busy && installState != null) {
            val installKey = provider.registryId ?: provider.id
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Box(Modifier.weight(1f)) {
                        AcpInstallProgressBar(installState)
                    }
                    ai.antigem.ui.designsystem.DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        kind = ai.antigem.ui.designsystem.DsButtonKind.SECONDARY,
                        size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                        minHeight = 34.dp,
                        onClick = { AcpAgentInstaller.cancel(installKey) },
                    )
                }
            }
        }
        installState?.error?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }
        probeMessage?.let { msg ->
            DsHintBanner(text = msg, tone = DsStatusTone.NEUTRAL)
        }
        probeError?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }

        DsSectionHeader(stringResource(R.string.agclio_acp_detail_connection))
        val connectionRows = buildList {
            add(
                AcpDetailRowItem(
                    title = stringResource(R.string.agclio_acp_providers_account),
                    subtitle = authSummary,
                    icon = DsRoundedIcons.External,
                    enabled = !busy,
                    onClick = { onOpenAccount(provider) },
                )
            )
            add(
                AcpDetailRowItem(
                    title = stringResource(if (probing) R.string.agclio_acp_detail_probing else R.string.agclio_acp_providers_check),
                    icon = DsRoundedIcons.Refresh,
                    enabled = !probing && !busy,
                    onClick = {
                        probing = true
                        probeMessage = null
                        probeError = null
                        scope.launch {
                            try {
                                val result = backend.probe(provider)
                                val auth = when {
                                    result.authState.equals("authenticated", ignoreCase = true) -> context.getString(R.string.agclio_acp_providers_signed_in)
                                    result.authState.equals("unauthenticated", ignoreCase = true) -> context.getString(R.string.agclio_acp_providers_signed_out)
                                    result.authState != null -> result.authState
                                    result.offersLogin -> context.getString(R.string.agclio_acp_providers_login_unknown)
                                    else -> context.getString(R.string.agclio_acp_providers_login_unreported)
                                }
                                probeMessage = listOfNotNull(
                                    provider.name,
                                    result.version,
                                    "ACP v${result.protocol}",
                                    auth,
                                ).joinToString(" · ")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                probeError = failure.message ?: context.getString(R.string.agclio_acp_detail_probe_failed)
                            } finally {
                                probing = false
                            }
                        }
                    },
                )
            )
            if (runningSessions > 0) {
                add(
                    AcpDetailRowItem(
                        title = stringResource(R.string.agclio_acp_providers_disconnect),
                        subtitle = activeSessions,
                        icon = DsRoundedIcons.Stop,
                        showChevron = false,
                        onClick = { backend.disconnectProvider(provider.id) },
                    )
                )
            }
        }
        DsSettingsGroup(connectionRows.size) { idx ->
            val row = connectionRows[idx]
            DsSettingsRow(
                title = row.title,
                subtitle = row.subtitle,
                icon = row.icon,
                showChevron = row.showChevron,
                enabled = row.enabled,
                onClick = row.onClick,
            )
        }

        if (showNativeCliTools) {
            DsSectionHeader(stringResource(R.string.agclio_acp_native_tools_section))
            val nativeToolRows = listOf(
                AcpDetailRowItem(
                    title = stringResource(R.string.agclio_acp_native_tools_open_tui),
                    subtitle = stringResource(R.string.agclio_acp_native_tools_open_tui_subtitle, nativeInteractiveCmd, activeWorkdir),
                    icon = DsRoundedIcons.Terminal,
                    enabled = !busy,
                    onClick = {
                        launchNativeTerminal(
                            command = nativeInteractiveCmd,
                            title = context.getString(R.string.agclio_acp_native_tools_session_tui, provider.name),
                        )
                    },
                ),
                AcpDetailRowItem(
                    title = stringResource(R.string.agclio_acp_native_tools_run_diagnostic),
                    subtitle = stringResource(R.string.agclio_acp_native_tools_run_diagnostic_subtitle, nativeDiagnosticCmd, activeWorkdir),
                    icon = DsRoundedIcons.Command,
                    enabled = !busy && nativeDiagnosticCmd.isNotBlank(),
                    onClick = {
                        launchNativeTerminal(
                            command = nativeDiagnosticCmd,
                            title = context.getString(R.string.agclio_acp_native_tools_session_diagnostic, provider.name),
                        )
                    },
                ),
            )
            DsSettingsGroup(nativeToolRows.size) { idx ->
                val row = nativeToolRows[idx]
                DsSettingsRow(
                    title = row.title,
                    subtitle = row.subtitle,
                    icon = row.icon,
                    showChevron = row.showChevron,
                    enabled = row.enabled,
                    onClick = row.onClick,
                )
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_acp_detail_config))

        val configRows = buildList {
            add(
                AcpDetailRowItem(
                    title = stringResource(R.string.agclio_acp_providers_edit),
                    icon = DsRoundedIcons.Edit,
                    onClick = { onEdit(provider) },
                )
            )
            if (catalogEntry != null && catalogEntry.supportedOnArm64) {
                add(
                    AcpDetailRowItem(
                        title = if (hasUpdate) stringResource(R.string.agclio_acp_providers_update_version, catalogEntry.version)
                            else stringResource(R.string.agclio_acp_providers_reinstall),
                        icon = DsRoundedIcons.Download,
                        enabled = !busy,
                        onClick = { AcpAgentInstaller.install(context, catalogEntry) },
                    )
                )
            }
            catalogEntry?.website?.let { url ->
                add(
                    AcpDetailRowItem(
                        title = stringResource(R.string.agclio_acp_providers_website),
                        icon = DsRoundedIcons.External,
                        onClick = { runCatching { uriHandler.openUri(url) } },
                    )
                )
            }
        }
        DsSettingsGroup(configRows.size) { idx ->
            val row = configRows[idx]
            DsSettingsRow(
                title = row.title,
                subtitle = row.subtitle,
                icon = row.icon,
                showChevron = row.showChevron,
                enabled = row.enabled,
                onClick = row.onClick,
            )
        }

        DsSettingsGroup(1) {
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_paseo_diagnostics),
                    icon = DsRoundedIcons.About,
                    expanded = showDiagnostics,
                    onClick = { showDiagnostics = !showDiagnostics },
                )
                ai.antigem.ui.designsystem.DsExpandableContent(expanded = showDiagnostics) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        Text(
                            text = versionSummary,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.agclio_acp_detail_runtime_auth, currentRuntime.id.substringAfterLast(':'), authSummary),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (capabilitySummary != null) {
                            Text(
                                text = stringResource(R.string.agclio_acp_detail_capabilities, capabilitySummary),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_acp_detail_manage))
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(if (provider.managedInstallDir != null) R.string.agclio_acp_providers_uninstall_remove else R.string.agclio_acp_providers_remove),
                icon = DsRoundedIcons.Delete,
                destructive = true,
                showChevron = false,
                enabled = !busy,
                onClick = { onDelete(provider) },
            )
        }
    }
}

// Never echo or execute custom adapter arguments, paths, credentials or wrapper commands.
private fun acpNativeInteractiveCommand(provider: AcpProvider): String {
    val name = provider.command.firstOrNull()?.substringAfterLast('/') ?: return ""
    return when (name) {
        "claude-agent-acp" -> "claude"
        "codex-acp" -> "codex"
        "vibe-acp" -> "vibe"
        "gemini", "qwen", "goose", "dsh", "opencode", "amp", "claude", "codex", "vibe" -> name
        else -> ""
    }
}

@Composable
private fun formatAcpCapabilitiesSummary(initialization: JsonObject?): String? {
    val caps = initialization?.get("agentCapabilities") as? JsonObject ?: return null
    val sessionCaps = caps["sessionCapabilities"] as? JsonObject
    val promptCaps = caps["promptCapabilities"] as? JsonObject
    val mcpCaps = caps["mcpCapabilities"] as? JsonObject
    fun flag(obj: JsonObject?, key: String): Boolean =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull == true
    val tags = buildList {
        if (flag(caps, "loadSession") || sessionCaps?.get("resume") is JsonObject) add(stringResource(R.string.agclio_acp_detail_resume))
        if (sessionCaps?.get("fork") is JsonObject) add(stringResource(R.string.agclio_acp_detail_fork))
        if (sessionCaps?.get("list") is JsonObject) add(stringResource(R.string.agclio_acp_detail_history))
        if (flag(promptCaps, "image")) add(stringResource(R.string.agclio_acp_detail_images))
        if (flag(promptCaps, "audio")) add(stringResource(R.string.agclio_acp_detail_audio))
        if (flag(promptCaps, "embeddedContext")) add(stringResource(R.string.agclio_acp_detail_embedded))
        if (flag(mcpCaps, "http")) add("HTTP MCP")
        if (flag(mcpCaps, "sse")) add("SSE MCP")
    }
    return tags.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
