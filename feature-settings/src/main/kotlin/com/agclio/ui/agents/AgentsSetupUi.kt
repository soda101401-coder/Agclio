package com.agclio.ui.agents

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedTools
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import com.agclio.ui.settings.cliJobFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.settings.SettingsPageBody
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.settings.AgentSetupDestination
import com.agclio.ui.settings.agentSetupDestination
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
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
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val acpPreferences = remember(context) { AcpPreferences.get(context) }
    val cardBg = dsGroupedCardColor()
    val visibleEnabled = enabled.takeIf { hasChosenAgents }.orEmpty()
    val canTurnOff = visibleEnabled.size > 1
    val requiresRestart = com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
    var pendingTarget by remember(enabled, runtimeReady, hasChosenAgents) { mutableStateOf<Set<AgentKind>?>(null) }
    val authCatalog by com.agclio.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val authStatuses = com.agclio.data.session.RustBridgeControlStore.currentAuthRows(authCatalog)
    val activeProfile = if (requiresRestart) com.agclio.data.local.AgentPersistentStorage.DEFAULT_PROFILE
        else com.agclio.data.local.AgentPersistentStorage.activeProfile(context)
    fun changeEnabled(kind: AgentKind, next: Boolean) {
        val actual = kind in visibleEnabled
        if (isApplying || next == actual || (!next && !canTurnOff)) return
        val nextSet = if (next) visibleEnabled + kind else visibleEnabled - kind
        if (requiresRestart && hasChosenAgents) pendingTarget = nextSet else onApply(nextSet)
    }
    val rustHostStatus by com.agclio.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val bridgeScope = RustPublicServices.sharedBridgeScope()
    LaunchedEffect(runtimeReady, rustHostStatus, bridgeScope) {
        if (runtimeReady && (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() ||
                rustHostStatus is com.agclio.data.local.LocalServerStatus.Running)) {
            com.agclio.data.session.RustBridgeControlStore.refreshAll()
        }
    }
    val signedInLabel = stringResource(R.string.claude_settings_screen_signed_in)
    val signingInLabel = stringResource(R.string.claude_settings_screen_signing_in)
    val signedOutLabel = stringResource(R.string.main_ui_sign_in_required)
    val enabledLabel = stringResource(R.string.agclio_agent_enabled)
    val tapEnableLabel = stringResource(R.string.agent_management_tap_enable)

    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val dshStatus by DshLocalRuntime.status.collectAsStateWithLifecycle()
    val dshProgress by DshLocalRuntime.installProgress.collectAsStateWithLifecycle()
    val dshCompletion = dshProgress?.takeIf { it.finished && it.runtimeId == runtime.id }
    val scope = rememberCoroutineScope()
    val installedCliMap by key(runtime.identity) {
        produceState<Map<String, Boolean>?>(
            initialValue = null,
            runtimeReady,
            requiresRestart,
            cliJobs.mapValues { it.value.inventoryRevision },
            dshCompletion,
        ) {
            if (!runtimeReady || requiresRestart) {
                value = null
                return@produceState
            }
            val origin = runtime.identity
            value = withContext(Dispatchers.IO) {
                val target = SharedTools.installedEnvironment(context, origin.id) ?: return@withContext null
                try {
                    SharedTools.inspectEnvironment(context, target)
                        .associate { it.toolId to (it.installed && it.compatible) }
                        .takeIf { RuntimeEnvironments.current(context).identity == origin }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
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
            return (toolId == "dsh" && dshStatus.runtimeId == runtime.id && dshStatus.phase == DshLocalRuntime.Phase.INSTALLING) ||
                cliJobs[toolId]?.let { it.runtimeId == runtime.id && it.running } == true
        }
        fun isCliKnownMissing(kind: AgentKind): Boolean {
            val toolId = cliToolIdFor(kind) ?: return false
            if (requiresRestart || (kind == AgentKind.DSH && dshRemote) || kind in visibleEnabled) return false
            return installedCliMap != null && installedCliMap?.get(toolId) == false
        }

        val (notInstalledBuiltInRows, installedBuiltInRows) = builtInRows.partition { (kind, _, _) ->
            isCliInstalling(kind) || isCliKnownMissing(kind)
        }
        if (installedBuiltInRows.isNotEmpty()) {
            DsSectionHeader(stringResource(R.string.agclio_acp_catalog_installed))
            DsSettingsGroup(count = installedBuiltInRows.size, containerColor = cardBg, dividerStartIndent = 54.dp,
                itemKey = { installedBuiltInRows[it].first }) { index ->
                val (kind, section, title) = installedBuiltInRows[index]
                val actual = kind in visibleEnabled
                val modeSubtitle = "ACP".takeIf { actual && AcpPreferences.builtIn(kind) != null && acpPreferences.selection(kind) == "acp" }
                val provider = com.agclio.data.session.RustBridgeControlStore.providerIdFor(kind)
                val ownsNativeAccount = acpPreferences.selection(kind) != "acp" && !(kind == AgentKind.DSH && dshRemote)
                val auth = authStatuses[provider]?.takeIf { ownsNativeAccount && it.runtimeId == null && it.profile == activeProfile }
                val phase = auth?.phase
                val destination = agentSetupDestination(actual, ownsNativeAccount, phase)
                val account = if (!actual) tapEnableLabel else when (phase) {
                    com.agclio.data.session.AuthPhase.SIGNED_IN -> auth?.email?.takeIf { it.isNotBlank() } ?: signedInLabel
                    com.agclio.data.session.AuthPhase.SIGNING_IN -> signingInLabel
                    com.agclio.data.session.AuthPhase.SIGNED_OUT -> signedOutLabel
                    com.agclio.data.session.AuthPhase.EXPIRED -> stringResource(R.string.agent_management_sign_in_again)
                    com.agclio.data.session.AuthPhase.ERROR -> stringResource(R.string.agy_cloud_ui_not_ready)
                    else -> null
                }
                DsSettingsRow(
                    title = title,
                    subtitle = agentManagementSubtitle(modeSubtitle, account, enabledLabel),
                    subtitleMaxLines = 1,
                    leading = {
                        AgentBrandLogo(
                            agent = kind,
                            size = com.agclio.ui.components.BrandLogoSizes.Settings,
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
            }
        }

        if (notInstalledBuiltInRows.isNotEmpty()) {
            DsSectionHeader(stringResource(R.string.agent_management_not_installed_section))
            DsSettingsGroup(count = notInstalledBuiltInRows.size, containerColor = cardBg, dividerStartIndent = 54.dp,
                itemKey = { notInstalledBuiltInRows[it].first }) { index ->
                val (kind, _, title) = notInstalledBuiltInRows[index]
                val cliToolId = cliToolIdFor(kind)
                val cliInstalling = isCliInstalling(kind)
                val job = cliToolId?.let(cliJobs::get)
                var requestFailed by remember(runtime.identity, job?.id, dshCompletion) { mutableStateOf(false) }
                val installFailed = requestFailed || !cliJobFailure(job, runtime.id).isNullOrBlank() ||
                    (cliToolId == "dsh" && !dshCompletion?.error.isNullOrBlank())
                val startCliInstall: () -> Unit = {
                    val origin = runtime.identity
                    if (cliToolId != null && RuntimeEnvironments.current(context).identity == origin) {
                        requestFailed = false
                        if (cliToolId == "dsh") {
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                DshLocalRuntime.install(context, origin = origin)
                                    .onFailure { requestFailed = true }
                            }
                        } else if (LocalCliJobs.start(context, cliToolId, "install", origin) == null) {
                            requestFailed = true
                        }
                    }
                }
                DsSettingsRow(
                    title = title,
                    subtitle = stringResource(
                        if (cliInstalling) R.string.onboarding_cli_installing
                        else if (installFailed) R.string.agclio_shared_tool_ui_install_failed
                        else R.string.agent_management_not_installed_hint
                    ),
                    subtitleMaxLines = 1,
                    leading = {
                        AgentBrandLogo(
                            agent = kind,
                            size = com.agclio.ui.components.BrandLogoSizes.Settings,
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
                    onClick = { if (!cliInstalling) startCliInstall() }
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
