package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import ai.antigem.ui.components.accent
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
            val accent = option.agent.accent()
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
                    Box(
                        Modifier
                            .size(20.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .border(1.5.dp, if (isOn) accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), RoundedCornerShape(6.dp))
                            .background(if (isOn) accent else Color.Transparent),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isOn) Text("✓", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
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

/** Settings → Agents: compact grouped list of agents, enable/disable entry, and ACP entry. */
@Composable
fun AgentsSettingsPage(
    enabled: Set<AgentKind>,
    onOpenAgent: (AgentKind) -> Unit,
    onOpenEnable: () -> Unit,
    onOpenAcp: () -> Unit,
    modifier: Modifier = Modifier,
    paseoRow: SettingsRowItem? = null
) {
    val colors = MaterialTheme.colorScheme
    val cardBg = dsGroupedCardColor()
    val neutralTint = colors.onSurface.copy(alpha = 0.86f)
    val agentRows = AGENT_OPTIONS.map { option ->
        val isOn = option.agent in enabled
        SettingsRowItem(
            icon = Icons.Outlined.Hub,
            tint = neutralTint,
            title = option.title,
            value = if (isOn) "已启用" else "未启用",
            valueColor = if (isOn) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.7f),
            brandMark = ai.antigem.ui.components.BrandMarks.forAgent(option.agent),
            onClick = {
                if (isOn) onOpenAgent(option.agent) else onOpenEnable()
            }
        )
    }
    val actionRows = buildList {
        add(
            SettingsRowItem(
                icon = Icons.Outlined.Checklist,
                tint = neutralTint,
                title = "启用与停用",
                onClick = onOpenEnable
            )
        )
        add(
            SettingsRowItem(
                icon = Icons.Outlined.Hub,
                tint = neutralTint,
                title = "ACP 管理",
                onClick = onOpenAcp
            )
        )
        if (paseoRow != null) add(paseoRow)
    }

    Column(
        modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        SettingsRowGroup(items = agentRows, cardBg = cardBg)
        SettingsRowGroup(items = actionRows, cardBg = cardBg)
    }
}

/** Settings → Agents → 启用与停用: grouped toggle list; Apply & Restart shown only after changes. */
@Composable
fun AgentsEnablePage(
    enabled: Set<AgentKind>,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    modifier: Modifier = Modifier
) {
    var selected by remember(enabled) { mutableStateOf(enabled) }
    var confirm by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val cardBg = dsGroupedCardColor()
    val hasChanges = selected != enabled

    Column(
        modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        GroupedSettingsSurface(count = AGENT_OPTIONS.size, color = cardBg) { index ->
            val option = AGENT_OPTIONS[index]
            val isOn = option.agent in selected
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = ai.antigem.theme.AntiGemDesign.sizes.settingsRowMinHeight)
                    .clickable {
                        val next = if (isOn) selected - option.agent else selected + option.agent
                        if (next.isNotEmpty()) selected = next
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AgentMark(option.agent, size = 24.dp)
                Spacer(Modifier.width(14.dp))
                Text(
                    text = option.title,
                    style = ai.antigem.theme.AntiGemDesign.typography.rowTitle,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (isOn) {
                    Icon(
                        imageVector = Icons.Outlined.Check,
                        contentDescription = null,
                        tint = colors.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        if (hasChanges || isApplying) {
            Button(
                onClick = { confirm = true },
                enabled = hasChanges && !isApplying,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = dsHighContrastFill(),
                    contentColor = dsOnHighContrastFill()
                ),
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isApplying) {
                    CircularProgressIndicator(
                        Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = dsOnHighContrastFill()
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.agents_setup_ui_restarting))
                } else {
                    Text(
                        stringResource(R.string.agents_setup_ui_apply_and_restart_app),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.agents_setup_ui_restart_to_apply), fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    stringResource(R.string.main_ui_the_local_server_stops_and_the_app),
                    fontSize = 13.5.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirm = false
                        onApply(selected)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = dsHighContrastFill(),
                        contentColor = dsOnHighContrastFill()
                    )
                ) { Text(stringResource(R.string.agents_setup_ui_restart_app)) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.accounts_ui_cancel)) } }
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
