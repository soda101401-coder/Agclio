package com.agclio.ui.agents

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpAgentInstaller
import com.agclio.data.agent.acp.AcpCatalogEntry
import com.agclio.data.agent.acp.AcpSessionFacade
import com.agclio.data.agent.acp.AcpInstallState
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.acp.AcpLoginSpec
import com.agclio.data.agent.acp.AcpCliAuthStatus
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.data.agent.acp.probeCliAuthStatus
import com.agclio.ui.cloud.OnAppResume
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.session.RustBridgeControlStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.navigation.AppRoute
import com.agclio.navigation.LocalAppNavigator
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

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
    authRefreshNonce: Int = 0,
    onBack: () -> Unit,
    onOpenAccount: (AcpProvider) -> Unit,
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

    val configuredAuthKeys = remember(provider.id, provider.environment) {
        AcpLoginSpec.configuredAuthEnvKeys(provider)
    }
    val authCatalog by RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val catalogAuth = remember(authCatalog, provider.id) {
        RustBridgeControlStore.currentAcpProviderAuth(authCatalog, provider.id)
    }
    var authRefreshTick by remember(provider.id, currentRuntime.identity) { mutableIntStateOf(0) }
    var cliAuth by remember(provider.id, currentRuntime.identity) { mutableStateOf<AcpCliAuthStatus?>(null) }
    LaunchedEffect(provider.id, currentRuntime.identity, authRefreshTick, authRefreshNonce) {
        cliAuth = runCatching { backend.probeCliAuthStatus(provider, hostOnly = true) }.getOrNull()
    }
    OnAppResume { authRefreshTick++ }
    val signedInStates = setOf("authenticated", "not_required")
    val effectiveAuthState = when {
        cliAuth?.state in signedInStates -> cliAuth?.state
        catalogAuth?.state != null -> catalogAuth.state
        else -> cliAuth?.state
    }
    val effectiveAuthLabel = when {
        cliAuth?.state in signedInStates -> cliAuth?.accountLabel ?: catalogAuth?.accountLabel
        catalogAuth?.state != null -> catalogAuth.accountLabel ?: cliAuth?.accountLabel
        else -> cliAuth?.accountLabel
    }
    val authSummary = when (effectiveAuthState) {
        "authenticated" -> effectiveAuthLabel ?: stringResource(R.string.agclio_acp_providers_signed_in)
        "unauthenticated" -> if (configuredAuthKeys.isNotEmpty()) {
            configuredAuthKeys.joinToString(", ")
        } else {
            stringResource(R.string.agclio_acp_providers_signed_out)
        }
        else -> if (configuredAuthKeys.isNotEmpty()) {
            configuredAuthKeys.joinToString(", ")
        } else {
            stringResource(R.string.agclio_acp_providers_login_unreported)
        }
    }
    val activeSessions = runningSessions.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.agclio_acp_providers_active_sessions, it, it)
    }
    val nativeInteractiveCmd = remember(provider.id, provider.registryId, provider.command) {
        acpNativeInteractiveCommand(provider)
    }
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
        ProviderAccountHeroCard(
            agent = null,
            brand = provider.name,
            state = projectProviderAccountHero(
                phase = when {
                    !installState?.error.isNullOrBlank() -> com.agclio.data.session.AuthPhase.ERROR
                    effectiveAuthState == "authenticated" || configuredAuthKeys.isNotEmpty() -> com.agclio.data.session.AuthPhase.SIGNED_IN
                    effectiveAuthState == "unauthenticated" -> com.agclio.data.session.AuthPhase.SIGNED_OUT
                    else -> null
                },
                pending = busy,
            ),
            cardBg = com.agclio.ui.designsystem.dsGroupedCardColor(),
            detail = provider.version?.takeIf { it.isNotBlank() },
            brandIcon = {
                AcpAgentIcon(
                    registryId = provider.registryId,
                    name = provider.name,
                    iconUrl = provider.iconUrl ?: catalogEntry?.iconUrl,
                )
            },
        )
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_acp_detail_enable),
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

        val configRows = buildList {
            if (catalogEntry != null && catalogEntry.supportedOnArm64) {
                add(
                    AcpDetailRowItem(
                        title = if (hasUpdate) stringResource(R.string.agclio_acp_providers_update_version, catalogEntry.version)
                            else stringResource(R.string.agclio_acp_providers_reinstall),
                        icon = DsRoundedIcons.Download,
                        enabled = !busy,
                        onClick = { AcpAgentInstaller.install(context, catalogEntry, force = !hasUpdate) },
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
        if (configRows.isNotEmpty()) DsSectionHeader(stringResource(R.string.agclio_acp_detail_config))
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
