package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.GroupedSettingsSurface
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.designsystem.SettingsRowGroup
import ai.antigem.ui.designsystem.SettingsRowItem
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsSpacedColumn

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
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.md)).clickable {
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
    val colors = MaterialTheme.colorScheme
    val cardBg = dsGroupedCardColor()
    val stateColor = if (actual) QuotaGreen else colors.onSurfaceVariant.copy(alpha = 0.6f)

    SettingsSection(
        footer = if (!actual) {
            if (requiresRestart) {
                "当前智能体未启用。开启上方开关并重启应用后，即可配置账号、CLI 与模型。"
            } else {
                "当前智能体未启用。开启上方开关后，即可配置账号、CLI 与模型。"
            }
        } else null,
        modifier = modifier
    ) {
        DsSettingsGroup(count = 1, containerColor = cardBg) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth()
                        .defaultMinSize(minHeight = AgclioDesign.sizes.settingsRowMinHeight)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AgentBrandLogo(
                        agent = agent,
                        size = ai.antigem.ui.components.BrandLogoSizes.Settings,
                        tone = BrandLogoTone.BrandColor
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "启用 ${agent.label()}",
                            style = AgclioDesign.typography.rowTitle,
                            color = colors.onSurface
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(stateColor))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = if (!actual) stringResource(R.string.agclio_agent_disabled)
                                else if (!canTurnOff) "${stringResource(R.string.agclio_agent_enabled)} · 至少保留一个智能体"
                                else stringResource(R.string.agclio_agent_enabled),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = stateColor
                            )
                        }
                    }
                    DsSwitch(
                        checked = actual,
                        onCheckedChange = { next ->
                            if (next != actual && (next || canTurnOff)) {
                                val nextSet = if (next) enabled + agent else enabled - agent
                                if (requiresRestart) {
                                    pendingTarget = nextSet
                                } else {
                                    onApply(nextSet)
                                }
                            }
                        },
                        enabled = !isApplying && (!actual || canTurnOff)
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

/** Settings → Agents & ACP: unified hub to toggle built-in agents, switch Native/ACP modes, and manage custom ACP. */
@Composable
fun AgentsSettingsPage(
    enabled: Set<AgentKind>,
    selected: Set<AgentKind>,
    onSelectionChange: (Set<AgentKind>) -> Unit,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    onNavigate: (SettingsSection) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val cardBg = dsGroupedCardColor()
    val colors = MaterialTheme.colorScheme
    val canTurnOff = enabled.size > 1
    val requiresRestart = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    var pendingTarget by remember(enabled) { mutableStateOf<Set<AgentKind>?>(null) }
    val paseoEnabled = remember(context) {
        ai.antigem.data.agent.paseo.PaseoConnectionPreferences(context).load().enabled
    }

    val builtInRows = listOf(
        Triple(AgentKind.AGY, SettingsSection.ANTIGRAVITY, "Antigravity"),
        Triple(AgentKind.CLAUDE, SettingsSection.CLAUDE, "Claude Code"),
        Triple(AgentKind.CODEX, SettingsSection.CODEX, "Codex"),
        Triple(AgentKind.OPENCODE, SettingsSection.OPENCODE, "OpenCode"),
        Triple(AgentKind.DSH, SettingsSection.DSH, "DeepSeek Harness"),
    )

    DsSpacedColumn(
        modifier.fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(top = LocalPageHeaderHeight.current)
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalSpacing = SettingsDesign.GroupSpacing
    ) {
        ai.antigem.ui.designsystem.DsSectionHeader(stringResource(R.string.settings_group_agents))
        DsSettingsGroup(count = builtInRows.size + 1, containerColor = cardBg) { index ->
            if (index < builtInRows.size) {
                val (kind, section, title) = builtInRows[index]
                val actual = kind in enabled
                val stateColor = if (actual) QuotaGreen else colors.onSurfaceVariant
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { onNavigate(section) }
                        .defaultMinSize(minHeight = AgclioDesign.sizes.settingsRowMinHeight)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AgentBrandLogo(
                        agent = kind,
                        size = ai.antigem.ui.components.BrandLogoSizes.Settings,
                        tone = BrandLogoTone.BrandColor
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, style = AgclioDesign.typography.rowTitle, color = colors.onSurface)
                        Text(
                            text = if (actual) stringResource(R.string.agclio_agent_enabled)
                            else stringResource(R.string.agclio_agent_disabled),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = stateColor
                        )
                    }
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
                }
            } else {
                ai.antigem.ui.designsystem.DsSettingsRow(
                    title = "Paseo",
                    subtitle = stringResource(
                        if (paseoEnabled) R.string.agclio_agent_enabled else R.string.agclio_agent_disabled
                    ),
                    leading = {
                        ai.antigem.ui.components.BrandLogo(ai.antigem.ui.components.BrandMarks.PASEO, size = 24.dp)
                    },
                    showChevron = true,
                    onClick = { onNavigate(SettingsSection.PASEO) }
                )
            }
        }
        AcpSettings(enabled, showBuiltInModes = true)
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
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentsApplyingDialog() {
    DsBottomSheet(onDismiss = {}, skipPartiallyExpanded = true, dismissible = false) {
        Row(Modifier.padding(horizontal = 22.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            DsActivityIndicator(diameter = 20.dp)
            Spacer(Modifier.width(14.dp))
            Column {
                Text(stringResource(R.string.agents_setup_ui_applying_agents), style = AgclioDesign.typography.rowTitle)
                Text(stringResource(R.string.agents_setup_ui_stopping_the_local_server_then_restarting_the), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
