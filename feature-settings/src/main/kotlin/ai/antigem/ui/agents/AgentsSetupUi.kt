package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRefreshStatusBanner
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSectionFooter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

private data class AgentOption(val agent: AgentKind, val title: String, @androidx.annotation.StringRes val description: Int)

private val AGENT_OPTIONS = listOf(
    AgentOption(
        AgentKind.AGY,
        "Antigravity",
        R.string.main_ui_google_s_coding_agent_through_the_agy
    ),
    AgentOption(
        AgentKind.CLAUDE,
        "Claude Code",
        R.string.main_ui_anthropic_s_claude_code_cli_on_this
    ),
    AgentOption(
        AgentKind.OPENCODE,
        "OpenCode",
        R.string.main_ui_open_source_coding_agent_200_providers_with
    ),
    AgentOption(
        AgentKind.CODEX,
        "Codex",
        R.string.main_ui_openai_s_codex_cli_on_this_device
    ),
    AgentOption(
        AgentKind.DSH,
        "DeepSeek Harness",
        R.string.settings_section_dsh_subtitle
    )
)

/**
 * The agents to run: tap to turn each on or off (at least one stays on). With several on, the new-chat screen
 * lets you pick the agent per chat; they share the chat list, status and accounts.
 */
@Composable
fun AgentSelector(selected: Set<AgentKind>, onSelect: (Set<AgentKind>) -> Unit, modifier: Modifier = Modifier, allowEmpty: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AGENT_OPTIONS.forEach { option ->
            val isOn = option.agent in selected
            DsGroupedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .semantics { toggleableState = ToggleableState(isOn) }
                    .clickable(role = Role.Checkbox) {
                        val next = if (isOn) selected - option.agent else selected + option.agent
                        if (allowEmpty || next.isNotEmpty()) onSelect(next)
                    },
                containerColor = if (isOn) dsSoftSelectedFill() else dsGroupedCardColor()
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    AgentMark(option.agent, size = 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(option.title, style = AgclioDesign.typography.rowTitle)
                        Text(stringResource(option.description), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(10.dp))
                    DsCheckbox(checked = isOn, onCheckedChange = null)
                }
            }
        }
        if (selected.size > 1) {
            SettingsSectionFooter(stringResource(R.string.agents_setup_ui_with_several_agents_on_pick_the_agent))
        }
    }
}

/**
 * First launch: which agents the app should run. Nothing is preselected: the user ticks one or more (the same
 * choice as Settings → Agents). Full screen, as step [step] of [total] of the setup.
 */
@Composable
fun AgentChoiceDialog(step: Int = 1, total: Int = 1, onConfirm: (Set<AgentKind>) -> Unit) {
    var selected by remember { mutableStateOf(emptySet<AgentKind>()) }
    ai.antigem.ui.onboarding.OnboardingStepScreen(
        step = step,
        total = total,
        accent = MaterialTheme.colorScheme.primary,
        icon = {
            // one mark per agent, two by two (fits the round icon)
            Box(Modifier.size(52.dp)) {
                val corners = listOf(Alignment.TopStart, Alignment.TopEnd, Alignment.BottomStart, Alignment.BottomEnd)
                AgentKind.entries.take(corners.size).forEachIndexed { i, agent ->
                    AgentMark(agent, size = 28.dp, modifier = Modifier.align(corners[i]))
                }
            }
        },
        title = stringResource(R.string.main_ui_choose_your_agents),
        subtitle = stringResource(R.string.main_ui_tick_the_coding_agents_you_want_to),
        primaryLabel = when (selected.size) {
            0 -> stringResource(R.string.main_ui_pick_at_least_one_agent)
            1 -> stringResource(R.string.main_ui_continue_with, selected.first().label())
            else -> stringResource(R.string.main_ui_continue_with_agents, selected.size)
        },
        primaryEnabled = selected.isNotEmpty(),
        onPrimary = { onConfirm(selected) }
    ) {
        AgentSelector(selected, { selected = it }, allowEmpty = true)
    }
}

/** Top status & transport-mode card embedded directly inside each Agent's own settings hub. */
@Composable
fun AgentHubControlCard(
    agent: AgentKind,
    enabled: Set<AgentKind>,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val actual = agent in enabled
    val canTurnOff = enabled.size > 1
    val requiresRestart = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    var pendingTarget by remember(agent, enabled) { mutableStateOf<Set<AgentKind>?>(null) }
    val cardBg = dsGroupedCardColor()
    val toggleAgent: (Boolean) -> Unit = { next ->
        if (next != actual && (next || canTurnOff)) {
            val nextSet = if (next) enabled + agent else enabled - agent
            if (requiresRestart) {
                pendingTarget = nextSet
            } else {
                onApply(nextSet)
            }
        }
    }

    SettingsSection(
        footer = if (!actual) {
            if (requiresRestart) {
                stringResource(R.string.agents_setup_ui_agent_disabled_restart)
            } else {
                stringResource(R.string.agents_setup_ui_agent_disabled)
            }
        } else null,
        modifier = modifier
    ) {
        DsSettingsGroup(count = 1, containerColor = cardBg) {
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(R.string.agents_setup_ui_enable_agent, agent.label()),
                    subtitle = if (actual && !canTurnOff) stringResource(R.string.agents_setup_ui_keep_one_agent) else null,
                    leading = {
                        AgentBrandLogo(
                            agent = agent,
                            size = ai.antigem.ui.components.BrandLogoSizes.Settings,
                            tone = BrandLogoTone.BrandColor
                        )
                    },
                    trailing = {
                        DsSwitch(
                            checked = actual,
                            onCheckedChange = toggleAgent,
                            enabled = !isApplying && (!actual || canTurnOff)
                        )
                    },
                    enabled = !isApplying && (!actual || canTurnOff),
                    onClick = { toggleAgent(!actual) }
                )
                if (isApplying) {
                    DsLoadingRow(
                        label = stringResource(R.string.agents_setup_ui_applying_agents),
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg)
                    )
                }
                if (actual) {
                    AgentTransportModeSection(agent)
                }
            }
        }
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

/** Settings → Agents & ACP: unified hub to toggle built-in agents and manage custom ACP providers. */
@Composable
fun AgentsSettingsPage(
    enabled: Set<AgentKind>,
    selected: Set<AgentKind>,
    onSelectionChange: (Set<AgentKind>) -> Unit,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    onNavigate: (SettingsSection) -> Unit = {},
    paseo: ai.antigem.data.agent.paseo.PaseoChatBackend? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val acpPreferences = remember(context) { AcpPreferences.get(context) }
    val cardBg = dsGroupedCardColor()
    val canTurnOff = enabled.size > 1
    val requiresRestart = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    var pendingTarget by remember(enabled) { mutableStateOf<Set<AgentKind>?>(null) }
    val paseoConfigState = paseo?.connectionConfig?.collectAsState()
    var fallbackPaseoEnabled by remember(context) {
        mutableStateOf(ai.antigem.data.agent.paseo.PaseoConnectionPreferences(context).load().enabled)
    }
    val paseoEnabled = paseoConfigState?.value?.enabled ?: fallbackPaseoEnabled
    val nativeLabel = stringResource(R.string.agclio_acp_overview_native)

    val builtInRows = listOf(
        Triple(AgentKind.AGY, SettingsSection.ANTIGRAVITY, "Antigravity"),
        Triple(AgentKind.CLAUDE, SettingsSection.CLAUDE, "Claude Code"),
        Triple(AgentKind.CODEX, SettingsSection.CODEX, "Codex"),
        Triple(AgentKind.OPENCODE, SettingsSection.OPENCODE, "OpenCode"),
        Triple(AgentKind.DSH, SettingsSection.DSH, "DeepSeek Harness"),
    )

    SettingsPageBody(modifier = modifier) {
        DsRefreshStatusBanner(
            visible = isApplying,
            label = stringResource(R.string.agents_setup_ui_applying_agents)
        )
        DsSectionHeader(stringResource(R.string.settings_group_agents))
        DsSettingsGroup(count = builtInRows.size + 1, containerColor = cardBg) { index ->
            if (index < builtInRows.size) {
                val (kind, section, title) = builtInRows[index]
                val actual = kind in enabled
                val modeSubtitle = if (actual && AcpPreferences.builtIn(kind) != null) {
                    if (acpPreferences.selection(kind) == "acp") "ACP" else nativeLabel
                } else null
                DsSettingsRow(
                    title = title,
                    subtitle = modeSubtitle,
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
                            onCheckedChange = { next ->
                                if (next != actual && (next || canTurnOff)) {
                                    val nextSet = if (next) enabled + kind else enabled - kind
                                    if (requiresRestart) pendingTarget = nextSet else onApply(nextSet)
                                }
                            },
                            enabled = !isApplying && (!actual || canTurnOff)
                        )
                    },
                    onClick = { onNavigate(section) }
                )
            } else {
                DsSettingsRow(
                    title = "Paseo",
                    leading = {
                        ai.antigem.ui.components.BrandLogo(ai.antigem.ui.components.BrandMarks.PASEO, size = 24.dp)
                    },
                    trailing = {
                        DsSwitch(
                            checked = paseoEnabled,
                            onCheckedChange = { next ->
                                if (paseo != null) {
                                    paseo.setEnabled(next)
                                } else {
                                    val prefs = ai.antigem.data.agent.paseo.PaseoConnectionPreferences(context)
                                    prefs.save(prefs.load().copy(enabled = next))
                                    fallbackPaseoEnabled = next
                                }
                            },
                            enabled = !isApplying
                        )
                    },
                    onClick = { onNavigate(SettingsSection.PASEO) }
                )
            }
        }
        AcpSettings(enabled, showBuiltInModes = false)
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
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.getTop(density)
    val topOffsetPx = statusBarTop + with(density) { 12.dp.roundToPx() }
    val shape = RoundedCornerShape(AgclioDesign.radii.lg)

    Popup(
        alignment = Alignment.TopCenter,
        offset = IntOffset(0, topOffsetPx),
        properties = PopupProperties(
            focusable = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = AgclioDesign.spacing.lg)
                .widthIn(max = 420.dp),
            shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
            border = BorderStroke(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            ),
            shadowElevation = 6.dp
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
}
