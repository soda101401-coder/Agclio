package com.agclio.ui.agents

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpAgentInstaller
import com.agclio.data.agent.acp.AcpCatalogEntry
import com.agclio.data.agent.acp.AcpSessionFacade
import com.agclio.data.agent.acp.AcpInstallState
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.acp.AcpLoginSpec
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.navigation.AppRoute
import com.agclio.navigation.LocalAppNavigator
import com.agclio.theme.AgclioDesign
import com.agclio.theme.QuotaGreen
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSubPage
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
    currentRuntime: RuntimeEnvironment,
    preferences: AcpPreferences,
    backend: AcpSessionFacade,
    onBack: () -> Unit,
    onOpenAccount: (AcpProvider) -> Unit,
    onEdit: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    com.agclio.ui.settings.ProviderFocusLeaseEffect(
        token = "acp-detail",
        providerWire = "acp",
        runtimeId = currentRuntime.id,
    )
    val navigator = LocalAppNavigator.current
    val uriHandler = LocalUriHandler.current
    val busy = installState?.running == true
    val hasUpdate = catalogEntry != null &&
        catalogEntry.version.isNotBlank() &&
        !provider.version.isNullOrBlank() &&
        catalogEntry.version != provider.version
    var showDiagnostics by remember(provider.id) { mutableStateOf(false) }

    val configuredAuthKeys = remember(provider.id, provider.environment) {
        AcpLoginSpec.configuredAuthEnvKeys(provider)
    }
    val authSummary = if (configuredAuthKeys.isNotEmpty()) {
        configuredAuthKeys.joinToString(", ")
    } else {
        stringResource(R.string.agclio_acp_providers_login_unreported)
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

    val capabilitySummary = formatAcpCapabilitiesSummary(null)
    val nativeInteractiveCmd = remember(provider.id, provider.registryId, provider.command) {
        acpNativeInteractiveCommand(provider)
    }
    val nativeDiagnosticCmd = nativeInteractiveCmd + " --version"
    val showNativeCliTools = nativeInteractiveCmd.isNotBlank() &&
        !com.agclio.data.preferences.AuthPreferences.currentRemoteMode
    val activeWorkdir = currentRuntime.projectsPath.takeIf { it.startsWith("/") } ?: currentRuntime.homePath

    fun launchNativeTerminal(command: String, title: String) {
        if (busy || command.isBlank() || com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() ||
            com.agclio.data.local.RuntimeEnvironments.current(context).id != currentRuntime.id) return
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
                        onCheckedChange = {
                            val updated = provider.copy(enabled = it)
                            backend.saveRegistryProvider(updated)
                        },
                    )
                },
                onClick = {
                    val updated = provider.copy(enabled = !provider.enabled)
                    backend.saveRegistryProvider(updated)
                },
            )
        }
        if (busy && installState != null) {
            SettingsContentCard { AcpInstallProgressBar(installState) }
        }
        installState?.error?.let { err ->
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
        DsSettingsGroup(connectionRows.size, dividerStartIndent = 54.dp) { idx ->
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
            DsSettingsGroup(nativeToolRows.size, dividerStartIndent = 54.dp) { idx ->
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
        DsSettingsGroup(configRows.size, dividerStartIndent = 54.dp) { idx ->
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
                    title = stringResource(R.string.agclio_diagnostics),
                    icon = DsRoundedIcons.About,
                    expanded = showDiagnostics,
                    onClick = { showDiagnostics = !showDiagnostics },
                )
                com.agclio.ui.designsystem.DsExpandableContent(expanded = showDiagnostics) {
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

// Map standalone ACP adapter binaries to their native CLI; otherwise use the configured executable basename.
private fun acpNativeInteractiveCommand(provider: AcpProvider): String {
    val raw = provider.command.firstOrNull()?.trim()?.takeIf { it.isNotBlank() } ?: return ""
    val name = raw.substringAfterLast('/')
    return when (name) {
        "claude-agent-acp" -> "claude"
        "codex-acp" -> "codex"
        "vibe-acp" -> "vibe"
        else -> name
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
