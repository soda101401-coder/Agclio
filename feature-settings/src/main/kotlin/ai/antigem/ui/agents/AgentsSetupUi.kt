package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRefreshStatusBanner
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTopStatusPopup
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.AgentSetupDestination
import ai.antigem.ui.settings.agentSetupDestination
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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

    val builtInRows = listOf(
        Triple(AgentKind.AGY, SettingsSection.ANTIGRAVITY, "Antigravity"),
        Triple(AgentKind.CLAUDE, SettingsSection.CLAUDE, "Claude Code"),
        Triple(AgentKind.CODEX, SettingsSection.CODEX, "Codex"),
        Triple(AgentKind.OPENCODE, SettingsSection.OPENCODE, "OpenCode"),
        Triple(AgentKind.DSH, SettingsSection.DSH, "DeepSeek Harness"),
    ).filter { runtimeReady || (it.first == AgentKind.DSH && dshRemote) }

    SettingsPageBody(modifier = modifier) {
        DsRefreshStatusBanner(
            visible = isApplying,
            label = stringResource(R.string.agents_setup_ui_applying_agents)
        )
        if (!runtimeReady) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = stringResource(R.string.agclio_chat_connection_runtime_missing),
                    subtitle = stringResource(R.string.agent_management_install_first),
                    showChevron = true, onClick = { onNavigate(SettingsSection.SERVERS) })
            }
        }
        val showPaseo = paseo != null && (runtimeReady || paseoRemote)
        if (builtInRows.isNotEmpty() || showPaseo) DsSectionHeader(stringResource(R.string.settings_group_agents))
        DsSettingsGroup(count = builtInRows.size + if (showPaseo) 1 else 0, containerColor = cardBg) { index ->
            if (index < builtInRows.size) {
                val (kind, section, title) = builtInRows[index]
                val actual = kind in visibleEnabled
                val modeSubtitle = "ACP".takeIf { actual && AcpPreferences.builtIn(kind) != null && acpPreferences.selection(kind) == "acp" }
                val provider = ai.antigem.data.session.RustBridgeControlStore.providerIdFor(kind)
                val ownsNativeAccount = acpPreferences.selection(kind) != "acp" && !(kind == AgentKind.DSH && dshRemote)
                val auth = authStatuses[provider]?.takeIf { ownsNativeAccount && it.runtimeId == null && it.profile == activeProfile }
                val phase = auth?.phase
                val destination = agentSetupDestination(actual, ownsNativeAccount, phase)
                val account = if (!actual) stringResource(R.string.agent_management_tap_enable) else when (phase) {
                    ai.antigem.data.session.AuthPhase.SIGNED_IN -> auth?.email?.takeIf { it.isNotBlank() } ?: signedInLabel
                    ai.antigem.data.session.AuthPhase.SIGNING_IN -> signingInLabel
                    ai.antigem.data.session.AuthPhase.SIGNED_OUT -> signedOutLabel
                    ai.antigem.data.session.AuthPhase.EXPIRED -> stringResource(R.string.agent_management_sign_in_again)
                    ai.antigem.data.session.AuthPhase.ERROR -> stringResource(R.string.agy_cloud_ui_not_ready)
                    else -> null
                }
                DsSettingsRow(
                    title = title,
                    subtitle = listOfNotNull(modeSubtitle, account).joinToString(" · ").ifBlank { null },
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
                    enabled = !isApplying,
                    onClick = {
                        when (destination) {
                            AgentSetupDestination.ENABLE -> changeEnabled(kind, true)
                            AgentSetupDestination.ACCOUNT -> onOpenAccount(kind)
                            AgentSetupDestination.DETAILS -> onNavigate(section)
                        }
                    }
                )
            } else {
                DsSettingsRow(
                    title = "Paseo",
                    subtitle = if (!paseoKnown) stringResource(R.string.agent_management_state_unknown) else null,
                    leading = {
                        ai.antigem.ui.components.BrandLogo(ai.antigem.ui.components.BrandMarks.PASEO, size = 24.dp)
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
        if (runtimeReady) AcpSettings(visibleEnabled, showBuiltInModes = false)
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

/** Shown while the server stops before the app restarts for a new agent selection. */
@Composable
fun AgentsApplyingDialog() {
    DsTopStatusPopup(
        topOffsetDp = 12.dp,
        shape = RoundedCornerShape(AgclioDesign.radii.lg),
        modifier = Modifier
            .padding(horizontal = AgclioDesign.spacing.lg)
            .widthIn(max = 420.dp),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = AgclioDesign.spacing.lg,
                vertical = AgclioDesign.spacing.md
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsActivityIndicator(
                diameter = 18.dp,
                color = MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = stringResource(R.string.agents_setup_ui_applying_agents),
                    style = AgclioDesign.typography.rowTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.agents_setup_ui_stopping_the_local_server_then_restarting_the),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
