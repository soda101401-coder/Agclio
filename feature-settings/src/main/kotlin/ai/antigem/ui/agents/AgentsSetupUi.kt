package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.GroupedSettingsSurface
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsRowGroup
import ai.antigem.ui.settings.SettingsRowItem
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.label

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
            val accent = MaterialTheme.colorScheme.primary
            Surface(
                onClick = {
                    val next = if (isOn) selected - option.agent else selected + option.agent
                    if (allowEmpty || next.isNotEmpty()) onSelect(next)
                },
                shape = RoundedCornerShape(16.dp),
                color = if (isOn) accent.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
                border = BorderStroke(if (isOn) 1.5.dp else 1.dp, if (isOn) accent.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    AgentMark(option.agent, size = 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(option.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(option.description), fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f))
                    }
                    Spacer(Modifier.width(10.dp))
                    DsCheckbox(checked = isOn, onCheckedChange = null)
                }
            }
        }
        if (selected.size > 1) {
            Text(
                stringResource(R.string.agents_setup_ui_with_several_agents_on_pick_the_agent),
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                modifier = Modifier.padding(horizontal = 4.dp)
            )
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

/** Settings → Agents: edit the enabled set and open configuration independently. */
@Composable
fun AgentsSettingsPage(
    enabled: Set<AgentKind>,
    selected: Set<AgentKind>,
    onSelectionChange: (Set<AgentKind>) -> Unit,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    onOpenAgent: (AgentKind) -> Unit,
    onOpenAcp: () -> Unit,
    modifier: Modifier = Modifier,
    paseoRow: SettingsRowItem? = null
) {
    var confirm by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val cardBg = dsGroupedCardColor()
    val hasChanges = selected != enabled
    val actionRows = buildList {
        add(SettingsRowItem(DsRoundedIcons.Hub, colors.onSurface,
            stringResource(R.string.agclio_agent_acp), onClick = onOpenAcp))
        if (paseoRow != null) add(paseoRow)
    }
    Column(modifier.fillMaxSize()
        .bouncyVerticalScroll(rememberScrollState())
        .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        DsSettingsGroup(AGENT_OPTIONS.size, containerColor = cardBg) { index ->
            val option = AGENT_OPTIONS[index]
            val actual = option.agent in enabled
            val checked = option.agent in selected
            val pending = actual != checked
            val stateColor = if (pending) ai.antigem.theme.AppColors.warning
                else if (actual) QuotaGreen else colors.onSurfaceVariant.copy(alpha = 0.6f)
            Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = AntiGemDesign.sizes.settingsRowMinHeight)
                .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(enabled = !isApplying) { onOpenAgent(option.agent) },
                    verticalAlignment = Alignment.CenterVertically) {
                    AgentBrandLogo(agent = option.agent, size = 24.dp, tone = BrandLogoTone.BrandColor)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(option.title, style = AntiGemDesign.typography.rowTitle, color = colors.onSurface)
                            Icon(DsRoundedIcons.Right, contentDescription = null,
                                tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(stateColor))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(if (pending) R.string.agclio_agent_pending
                                else if (actual) R.string.agclio_agent_enabled else R.string.agclio_agent_disabled),
                                style = AntiGemDesign.typography.rowSubtitle, color = stateColor)
                        }
                    }
                }
                DsSwitch(checked, { next ->
                    val newSet = if (next) selected + option.agent else selected - option.agent
                    if (newSet.isNotEmpty()) onSelectionChange(newSet)
                }, enabled = !isApplying && (!checked || selected.size > 1))
            }
        }
        SettingsRowGroup(items = actionRows, cardBg = cardBg)
        if (hasChanges || isApplying) {
            DsButton(
                text = stringResource(if (isApplying) R.string.agents_setup_ui_restarting else R.string.agents_setup_ui_apply_and_restart_app),
                onClick = { confirm = true },
                kind = DsButtonKind.PRIMARY, enabled = hasChanges && !isApplying,
                loading = isApplying, modifier = Modifier.fillMaxWidth()
            )
        }
    }
    if (confirm) {
        DsConfirmDialog(
            title = stringResource(R.string.agents_setup_ui_restart_to_apply),
            message = stringResource(R.string.main_ui_the_local_server_stops_and_the_app),
            confirmLabel = stringResource(R.string.agents_setup_ui_restart_app),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { confirm = false; onApply(selected) },
            onDismiss = { confirm = false }
        )
    }
}

/** Shown while the server stops before the app restarts for a new agent selection. */
@Composable
fun AgentsApplyingDialog() {
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Row(Modifier.padding(horizontal = 22.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(stringResource(R.string.agents_setup_ui_applying_agents), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(stringResource(R.string.agents_setup_ui_stopping_the_local_server_then_restarting_the), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        }
    }
}
