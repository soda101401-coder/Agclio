package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.OnboardingBootstrapCoordinator
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedTools
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.AgentSetupDestination
import ai.antigem.ui.settings.agentSetupDestination
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Provider details configure native/ACP transport only. The global Agent list owns enablement. */
@Composable
fun AgentTransportCard(agent: AgentKind) {
    if (AcpPreferences.builtIn(agent) != null) DsSettingsGroup(1) { AgentTransportModeSection(agent) }
}

/** A disabled provider detail is a navigation shortcut, never a second activation surface. */
@Composable
fun AgentManagementLink(onOpenAgents: () -> Unit, onOpenRuntime: (() -> Unit)? = null) {
    SettingsPageBody {
        if (onOpenRuntime != null) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = stringResource(R.string.agclio_chat_connection_runtime_missing),
                    subtitle = stringResource(R.string.agent_management_install_first),
                    showChevron = true, onClick = onOpenRuntime)
            }
        } else {
            DsSettingsGroup(1) {
                DsSettingsRow(title = stringResource(R.string.agent_management_open),
                    subtitle = stringResource(R.string.agent_management_disabled_detail),
                    showChevron = true, onClick = onOpenAgents)
            }
        }
    }
}

/** Enablement and authentication are distinct; keep a real one-line subtitle during auth refresh. */
internal fun agentManagementSubtitle(mode: String?, account: String?, enabledLabel: String): String =
    listOfNotNull(mode, account).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { enabledLabel }

/** Settings → Agents & ACP: unified hub to toggle built-in agents and manage custom ACP providers. */
@Composable
fun AgentsSettingsPage(
    enabled: Set<AgentKind>,
    hasChosenAgents: Boolean,
    runtimeReady: Boolean,
    dshRemote: Boolean,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    onNavigate: (SettingsSection) -> Unit = {},
    onOpenAccount: (AgentKind) -> Unit = {},
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val acpPreferences = remember(context) { AcpPreferences.get(context) }
    val cardBg = dsGroupedCardColor()
    val visibleEnabled = enabled.takeIf { hasChosenAgents }.orEmpty()
    val canTurnOff = visibleEnabled.size > 1
    val requiresRestart = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    var pendingTarget by remember(enabled, runtimeReady, hasChosenAgents) { mutableStateOf<Set<AgentKind>?>(null) }
    val paseoConfigState = paseo?.connectionConfig?.collectAsStateWithLifecycle()
    val paseoObserved = paseo?.observedConfigScope?.collectAsStateWithLifecycle()?.value
    val bridgeScope = RustPublicServices.sharedBridgeScope()
    val paseoKnown = paseoObserved == bridgeScope
    LaunchedEffect(context, paseo, runtimeReady, bridgeScope) { if (runtimeReady) paseo?.refreshIfInUse() }
    val paseoEnabled = paseoKnown && paseoConfigState?.value?.enabled == true
    val paseoRemote = paseoKnown && paseoConfigState?.value?.let { config ->
        val host = ai.antigem.data.preferences.AuthPreferences.hostOf(config.endpoint)
        config.mode.name == "MANUAL" && host.isNotBlank() && !ai.antigem.data.preferences.AuthPreferences.isLoopbackHost(host)
    } == true
    val authCatalog by ai.antigem.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val authStatuses = ai.antigem.data.session.RustBridgeControlStore.currentAuthRows(authCatalog)
    val activeProfile = if (requiresRestart) ai.antigem.data.local.AgentPersistentStorage.DEFAULT_PROFILE
        else ai.antigem.data.local.AgentPersistentStorage.activeProfile(context)
    fun changeEnabled(kind: AgentKind, next: Boolean) {
        val actual = kind in visibleEnabled
        if (isApplying || next == actual || (!next && !canTurnOff)) return
        val nextSet = if (next) visibleEnabled + kind else visibleEnabled - kind
        if (requiresRestart && hasChosenAgents) pendingTarget = nextSet else onApply(nextSet)
    }
    val rustHostStatus by ai.antigem.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    LaunchedEffect(runtimeReady, rustHostStatus, bridgeScope) {
        if (runtimeReady && (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
                rustHostStatus is ai.antigem.data.local.LocalServerStatus.Running)) {
            ai.antigem.data.session.RustBridgeControlStore.refreshAll()
        }
    }
    val signedInLabel = stringResource(R.string.claude_settings_screen_signed_in)
    val signingInLabel = stringResource(R.string.claude_settings_screen_signing_in)
    val signedOutLabel = stringResource(R.string.main_ui_sign_in_required)
    val enabledLabel = stringResource(R.string.agclio_agent_enabled)
    val tapEnableLabel = stringResource(R.string.agent_management_tap_enable)

    val cliJobs by remember(context) { LocalCliJobs.observe(context) }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val dshStatus by DshLocalRuntime.status.collectAsStateWithLifecycle()
    val installedCliMap by produceState<Map<String, Boolean>?>(
        initialValue = null,
        runtimeReady,
        requiresRestart,
        cliJobs,
        dshStatus.phase,
    ) {
        if (!runtimeReady || requiresRestart) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val runtime = RuntimeEnvironments.current(context)
            val target = SharedTools.installedEnvironment(context, runtime.id) ?: return@withContext null
            runCatching {
                SharedTools.inspectEnvironment(context, target)
                    .associate { it.toolId to (it.installed && it.compatible) }
            }.getOrNull()
        }
    }

    val allBuiltInRows = listOf(
        Triple(AgentKind.AGY, SettingsSection.ANTIGRAVITY, "Antigravity"),
        Triple(AgentKind.CLAUDE, SettingsSection.CLAUDE, "Claude Code"),
        Triple(AgentKind.CODEX, SettingsSection.CODEX, "Codex"),
        Triple(AgentKind.OPENCODE, SettingsSection.OPENCODE, "OpenCode"),
        Triple(AgentKind.DSH, SettingsSection.DSH, "DeepSeek Harness"),
    )
    // Hide local CLI switches while local Linux runtime is not installed (except remote DSH).
    val builtInRows = if (runtimeReady || requiresRestart) allBuiltInRows
        else allBuiltInRows.filter { (kind, _, _) -> kind == AgentKind.DSH && dshRemote }

    SettingsPageBody(modifier = modifier) {
        if (!runtimeReady && !requiresRestart) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = stringResource(R.string.agclio_chat_connection_runtime_missing),
                    subtitle = stringResource(R.string.agent_management_install_first),
                    showChevron = true, onClick = { onNavigate(SettingsSection.SERVERS) })
            }
        }
        fun cliToolIdFor(kind: AgentKind): String? = when (kind) {
            AgentKind.AGY -> "agy"
            AgentKind.CLAUDE -> "claude"
            AgentKind.CODEX -> "codex"
            AgentKind.OPENCODE -> "opencode"
            AgentKind.DSH -> "dsh"
            else -> null
        }
        fun isCliInstalling(kind: AgentKind): Boolean {
            val toolId = cliToolIdFor(kind) ?: return false
            if (requiresRestart || (kind == AgentKind.DSH && dshRemote)) return false
            return (toolId == "dsh" && dshStatus.phase == DshLocalRuntime.Phase.INSTALLING) ||
                cliJobs[toolId]?.running == true
        }
        fun isCliKnownMissing(kind: AgentKind): Boolean {
            val toolId = cliToolIdFor(kind) ?: return false
            if (requiresRestart || (kind == AgentKind.DSH && dshRemote) || kind in visibleEnabled) return false
            return installedCliMap != null && installedCliMap?.get(toolId) == false
        }

        val (notInstalledBuiltInRows, installedBuiltInRows) = builtInRows.partition { (kind, _, _) ->
            isCliInstalling(kind) || isCliKnownMissing(kind)
        }
        val showPaseo = paseo != null && (runtimeReady || paseoRemote)

        if (installedBuiltInRows.isNotEmpty() || showPaseo) {
            DsSectionHeader(stringResource(R.string.agclio_acp_catalog_installed))
            DsSettingsGroup(count = installedBuiltInRows.size + if (showPaseo) 1 else 0, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                if (index < installedBuiltInRows.size) {
                    val (kind, section, title) = installedBuiltInRows[index]
                    val actual = kind in visibleEnabled
                    val modeSubtitle = "ACP".takeIf { actual && AcpPreferences.builtIn(kind) != null && acpPreferences.selection(kind) == "acp" }
                    val provider = ai.antigem.data.session.RustBridgeControlStore.providerIdFor(kind)
                    val ownsNativeAccount = acpPreferences.selection(kind) != "acp" && !(kind == AgentKind.DSH && dshRemote)
                    val auth = authStatuses[provider]?.takeIf { ownsNativeAccount && it.runtimeId == null && it.profile == activeProfile }
                    val phase = auth?.phase
                    val destination = agentSetupDestination(actual, ownsNativeAccount, phase)
                    val account = if (!actual) tapEnableLabel else when (phase) {
                        ai.antigem.data.session.AuthPhase.SIGNED_IN -> auth?.email?.takeIf { it.isNotBlank() } ?: signedInLabel
                        ai.antigem.data.session.AuthPhase.SIGNING_IN -> signingInLabel
                        ai.antigem.data.session.AuthPhase.SIGNED_OUT -> signedOutLabel
                        ai.antigem.data.session.AuthPhase.EXPIRED -> stringResource(R.string.agent_management_sign_in_again)
                        ai.antigem.data.session.AuthPhase.ERROR -> stringResource(R.string.agy_cloud_ui_not_ready)
                        else -> null
                    }
                    DsSettingsRow(
                        title = title,
                        subtitle = agentManagementSubtitle(modeSubtitle, account, enabledLabel),
                        subtitleMaxLines = 1,
                        leading = {
                            AgentBrandLogo(
                                agent = kind,
                                size = ai.antigem.ui.components.BrandLogoSizes.Settings,
                                tone = BrandLogoTone.BrandColor
                            )
                        },
                        trailing = {
                            DsSwitch(
                                checked = actual,
                                onCheckedChange = { next -> changeEnabled(kind, next) },
                                enabled = !isApplying && (!actual || canTurnOff)
                            )
                        },
                        onClick = {
                            when {
                                destination == AgentSetupDestination.ENABLE -> changeEnabled(kind, true)
                                destination == AgentSetupDestination.ACCOUNT -> onOpenAccount(kind)
                                else -> onNavigate(section)
                            }
                        }
                    )
                } else {
                    DsSettingsRow(
                        title = "Paseo",
                        subtitle = when {
                            !paseoKnown -> stringResource(R.string.agent_management_state_unknown)
                            paseoEnabled -> enabledLabel
                            else -> tapEnableLabel
                        },
                        subtitleMaxLines = 1,
                        leading = {
                            ai.antigem.ui.components.BrandLogo(
                                ai.antigem.ui.components.BrandMarks.PASEO,
                                size = ai.antigem.ui.components.BrandLogoSizes.Settings
                            )
                        },
                        trailing = if (paseoKnown) ({
                            DsSwitch(
                                checked = paseoEnabled,
                                onCheckedChange = { next -> paseo?.setEnabled(next) },
                                enabled = !isApplying && paseo != null
                            )
                        }) else null,
                        onClick = if (paseoKnown) ({ onNavigate(SettingsSection.PASEO) }) else null
                    )
                }
            }
        }

        if (notInstalledBuiltInRows.isNotEmpty()) {
            DsSectionHeader(stringResource(R.string.agent_management_not_installed_section))
            DsSettingsGroup(count = notInstalledBuiltInRows.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                val (kind, _, title) = notInstalledBuiltInRows[index]
                val cliToolId = cliToolIdFor(kind)
                val cliInstalling = isCliInstalling(kind)
                val startCliDownload: () -> Unit = {
                    if (cliToolId != null) {
                        OnboardingBootstrapCoordinator.installCli(context, cliToolId)
                    }
                }
                DsSettingsRow(
                    title = title,
                    subtitle = stringResource(
                        if (cliInstalling) R.string.onboarding_cli_installing
                        else R.string.agent_management_not_installed_hint
                    ),
                    subtitleMaxLines = 1,
                    leading = {
                        AgentBrandLogo(
                            agent = kind,
                            size = ai.antigem.ui.components.BrandLogoSizes.Settings,
                            tone = BrandLogoTone.BrandColor
                        )
                    },
                    trailing = {
                        if (cliInstalling) {
                            Text(
                                text = stringResource(R.string.onboarding_cli_installing),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Download,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = stringResource(R.string.agent_management_download_cli),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    },
                    enabled = !cliInstalling,
                    onClick = { if (!cliInstalling) startCliDownload() }
                )
            }
        }
        AcpSettings(visibleEnabled, showBuiltInModes = false)
    }

    pendingTarget?.let { nextSet ->
        DsConfirmDialog(
            title = stringResource(R.string.agents_setup_ui_restart_to_apply),
            message = stringResource(R.string.main_ui_the_local_server_stops_and_the_app),
            confirmLabel = stringResource(R.string.agents_setup_ui_restart_app),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { pendingTarget = null; onApply(nextSet) },
            onDismiss = { pendingTarget = null }
        )
    }
}
