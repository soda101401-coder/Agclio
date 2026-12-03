package ai.antigem.ui.claude

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.agents.AgentMark
import androidx.compose.foundation.lazy.itemsIndexed
import ai.antigem.ui.models.modelMatches
import ai.antigem.ui.models.GroupMoveButton
import ai.antigem.ui.models.EditGroupsBanner
import ai.antigem.ui.models.EditGroupsAction
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.ModelChoiceGroupLabel
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeChatBackend
import ai.antigem.data.agent.claude.contextLabel
import ai.antigem.data.agent.claude.thinkingLabel
import ai.antigem.data.agent.claude.ClaudeQuotaGroups
import ai.antigem.theme.QuotaRed
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.QuotaAgent
import kotlinx.coroutines.delay

private fun compactTokens(n: Long): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1000 -> "${n / 1000}k"
    else -> n.toString()
}

/** Model picker for Claude chats: CLI models, provider models and plan quota groups. */
@Composable
fun ClaudeModelSheet(
    backend: ClaudeChatBackend,
    account: ClaudeAccountManager,
    onDismiss: () -> Unit
) {
    val models by backend.modelInfos.collectAsState()
    val fallback by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val active by backend.activeModel.collectAsState()
    val refreshingModels by backend.isRefreshingModels.collectAsState()
    val refreshingUsage by account.isRefreshingUsage.collectAsState()
    val modelsError by backend.modelsError.collectAsState()
    val usage by account.usage.collectAsState()
    val liveLimits by backend.rateLimits.collectAsState()
    val providers by backend.providers.collectAsState()
    val accountState by account.state.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    val groupOverrides by ModelGroupPrefs.overrides(QuotaAgent.CLAUDE).collectAsState()
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.CLAUDE).collectAsState()
    var editingGroups by remember { mutableStateOf(false) }
    // plan limits as groups: "All models" (5h + 7d) and one per model with its own weekly share (Fable)
    val quotaGroups = remember(usage, liveLimits) { ClaudeQuotaGroups.groups(usage, liveLimits) }

    LaunchedEffect(Unit) {
        // the bridge's cached usage is fine when it was loaded a moment ago; after that, ask for fresh numbers
        val stale = System.currentTimeMillis() - account.usageUpdatedAt.value > 5 * 60_000L
        account.refreshUsage(force = stale)
        backend.refreshProviders()
    }

    val signedOut = accountState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT
    val rows = remember(signedOut, models, fallback) {
        when {
            signedOut -> emptyList()
            models.isNotEmpty() -> models.map { Triple(it.value, it.displayName.ifBlank { it.value }, it.description) }
            else -> fallback.filter { ClaudeChatBackend.providerOf(it.id).isEmpty() }
                .map { Triple(it.id, it.displayName, it.description) }
        }
    }
    val customSections = remember(providers) { providers.filter { it.models.isNotEmpty() } }
    val planGroups = quotaGroups.takeIf { rows.isNotEmpty() }.orEmpty()
    val byGroup = remember(rows, planGroups, groupOverrides) {
        rows.groupBy { (value, name, _) -> ClaudeQuotaGroups.groupOf(value, name, planGroups, groupOverrides)?.id }
    }
    val modelGroup = stringResource(R.string.codex_chat_ui_all_models)
    ModelChoiceSheet(
        onDismiss = onDismiss,
        refreshing = refreshingModels || refreshingUsage,
        modelCount = rows.size + customSections.sumOf { it.models.size },
        onRefresh = {
            backend.refreshInfo(force = true)
            account.refreshUsage(force = true, recheckSignIn = true)
        },
        actions = {
            if (planGroups.size > 1) EditGroupsAction(editingGroups, AppColors.primary) { editingGroups = !editingGroups }
        }
    ) { query, noMatches, choose ->
        if (active != null) item("active") {
            ModelChoiceMessage(stringResource(R.string.claude_chat_controls_this_chat_is_running, active.toString()))
        }
        if (editingGroups) item("edit") { EditGroupsBanner(AppColors.primary) { editingGroups = false } }

        if (signedOut) item("signed-out") {
            ModelChoiceMessage(stringResource(R.string.claude_chat_controls_sign_in_to_claude_code_settings_claude))
        } else if (rows.isEmpty()) item("unavailable") {
            ModelChoiceMessage(
                if (refreshingModels) stringResource(R.string.claude_chat_controls_loading_claude_s_models)
                else modelsError ?: stringResource(R.string.claude_chat_controls_claude_code_has_not_listed_its_models),
                error = !refreshingModels && modelsError != null
            )
        }

        var first = true
        (planGroups + listOf(null)).forEachIndexed { i, group ->
            val title = group?.title ?: modelGroup
            val shown = byGroup[group?.id].orEmpty().filter { (id, name, desc) ->
                modelMatches(query, "Claude", title, id, name, desc)
            }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                item("group:${group?.id.orEmpty()}") {
                    ModelChoiceGroupLabel(title, shown.size, firstGroup, group?.headerWindows.orEmpty())
                }
                itemsIndexed(shown, key = { _, model -> "native:${model.first}" }, contentType = { _, _ -> "model" }) { index, (value, name, desc) ->
                    ModelChoiceRow(
                        name, desc, index, shown.size, value == selected,
                        onSelect = { choose { backend.selectModel(value) } },
                        enabled = !editingGroups,
                        leading = { AgentMark(AgentKind.CLAUDE, size = 24.dp) },
                        extra = if (editingGroups) {
                            {
                                GroupMoveButton(
                                    current = group,
                                    automatic = ClaudeQuotaGroups.autoGroup(value, name, planGroups),
                                    isMoved = planGroups.any { it.id == groupOverrides[value] },
                                    groups = planGroups,
                                    accent = MaterialTheme.colorScheme.primary,
                                    onPick = { ModelGroupPrefs.setGroup(QuotaAgent.CLAUDE, value, it) }
                                )
                            }
                        } else null
                    )
                }
            }
        }

        customSections.forEach { provider ->
            val shown = provider.models.filter { model ->
                modelMatches(query, provider.name, model.name.orEmpty(), model.id)
            }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                item("provider:${provider.id}") {
                    ModelChoiceGroupLabel(provider.name, shown.size, firstGroup)
                }
                itemsIndexed(shown, key = { _, model -> "custom:${provider.id}/${model.id}" }, contentType = { _, _ -> "model" }) { index, model ->
                    val value = "@${provider.id}/${model.id}"
                    val ctxLabel = model.contextLabel(provider)
                    val description = listOfNotNull(
                        model.id.takeIf { !model.name.isNullOrBlank() },
                        ctxLabel ?: "上下文未知",
                        model.thinkingLabel(provider)
                    ).joinToString(" · ")
                    ModelChoiceRow(
                        model.name?.takeIf { it.isNotBlank() } ?: model.id,
                        description, index, shown.size, value == selected,
                        onSelect = { choose { backend.selectModel(value) } },
                        warning = ctxLabel == null
                    )
                }
            }
        }

        if (first && query.isNotEmpty()) item("no-matches") { ModelChoiceMessage(noMatches) }
    }
}

/** Context window usage of the open chat (the `/context` command). */
@Composable
fun ClaudeContextDialog(backend: ClaudeChatBackend, onDismiss: () -> Unit) {
    val ctx by backend.contextUsage.collectAsState()
    LaunchedEffect(Unit) { backend.refreshContextUsage() }
    DsConfirmDialog(
        title = stringResource(R.string.claude_chat_controls_context_window),
        confirmLabel = stringResource(R.string.agent_sheet_ui_refresh),
        dismissLabel = stringResource(R.string.accounts_ui_close),
        onConfirm = { backend.refreshContextUsage() },
        onDismiss = onDismiss
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val c = ctx
            if (c == null) {
                Text(stringResource(R.string.claude_chat_controls_context_usage_shows_once_this_chat_has), fontSize = 13.sp)
            } else {
                Text(stringResource(R.string.claude_chat_controls_of_tokens_used, (compactTokens(c.totalTokens)).toString(), (compactTokens(c.maxTokens)).toString(), (c.percentage.toInt()).toString()), fontSize = 13.sp)
                UsageBar(stringResource(R.string.claude_chat_controls_used), c.percentage / 100.0, null)
                DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                c.categories.forEach { cat ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(cat.name, fontSize = 12.5.sp)
                        Text(compactTokens(cat.tokens), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    }
                }
                Text(
                    stringResource(R.string.claude_chat_controls_send_compact_to_summarize_the_conversation_and),
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}

/** Plan limits and this chat's cost (the `/usage` command). */
@Composable
fun ClaudeUsageDialog(account: ClaudeAccountManager, backend: ClaudeChatBackend, onDismiss: () -> Unit) {
    val conversation by backend.currentConversation.collectAsState()
    val defaultUsage by account.usage.collectAsState()
    val defaultStatus by account.status.collectAsState()
    val sessionAccount by account.sessionAccount.collectAsState()
    val id = conversation?.id
    val scoped = id?.let(backend::requiresNativeAccount) == true
    val runtime = id?.let(backend::nativeRuntimeId)
    val native = sessionAccount?.takeIf { it.sessionId == id && it.runtimeId == runtime }
    val usage = if (scoped) native?.usage else defaultUsage
    val status = if (scoped) native?.status else defaultStatus
    val refresh = {
        if (!scoped) account.refreshUsage(force = true)
        else if (id != null && runtime != null) account.refreshSessionAccount(id, runtime, force = true)
        else account.clearSessionAccount()
    }
    val live by backend.rateLimits.collectAsState()
    val cost by backend.sessionCost.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    // usage and cost are shown for Claude's own models only (a provider's cost from the CLI is a guess)
    if (ClaudeChatBackend.providerOf(selected).isNotEmpty()) {
        DsConfirmDialog(
            title = stringResource(R.string.claude_chat_controls_usage),
            message = stringResource(R.string.claude_chat_controls_custom_provider_usage_note, backend.modelLabel(selected)),
            confirmLabel = stringResource(R.string.accounts_ui_close),
            dismissLabel = stringResource(R.string.accounts_ui_close),
            onConfirm = onDismiss,
            onDismiss = onDismiss
        )
        return
    }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(id, runtime) {
        loading = true
        refresh()
        delay(1_500)
        loading = false
    }
    val plan = (usage?.subscription_type ?: status?.auth?.subscriptionType)?.let { ai.antigem.ui.agents.claudePlanLabel(it) }
    DsConfirmDialog(
        title = stringResource(R.string.claude_chat_controls_usage),
        confirmLabel = stringResource(R.string.agent_sheet_ui_refresh),
        dismissLabel = stringResource(R.string.accounts_ui_close),
        onConfirm = refresh,
        onDismiss = onDismiss
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                listOfNotNull("Claude Code", plan?.let { stringResource(R.string.claude_chat_controls_plan_suffix, it) }).joinToString(" · "),
                fontSize = 12.sp,
                color = AppColors.primary
            )
            val rl = usage?.rate_limits
            // live windows from the chat stream are fresher than the cached call
            val five = live["five_hour"]?.let { it.utilization to formatReset(null, it.resetsAt) }
                ?: rl?.five_hour?.let { (it.utilization ?: 0.0) / 100.0 to formatReset(it.resets_at) }
            val week = live["seven_day"]?.let { it.utilization to formatReset(null, it.resetsAt) }
                ?: rl?.seven_day?.let { (it.utilization ?: 0.0) / 100.0 to formatReset(it.resets_at) }
            when {
                five != null || week != null -> {
                    five?.let { UsageBar(stringResource(R.string.claude_chat_controls_current_session_five_hour), it.first, it.second) }
                    week?.let { UsageBar(stringResource(R.string.claude_chat_controls_this_week_all_models), it.first, it.second) }
                    // a model's own weekly share (Fable on Max), on top of the all-models limit
                    ClaudeQuotaGroups.scopedLimits(rl).forEach { UsageBar(stringResource(R.string.claude_chat_controls_this_week_scoped, it.name), it.used, formatReset(it.resetsAt)) }
                }
                loading -> DsLoadingRow(stringResource(R.string.claude_chat_controls_loading_plan_usage))
                usage != null && !usage!!.rate_limits_available ->
                    Text(stringResource(R.string.claude_chat_controls_plan_limits_do_not_apply_to_this), fontSize = 13.sp)
                else -> Text(stringResource(R.string.claude_chat_controls_plan_usage_is_not_available_right_now), fontSize = 13.sp)
            }
            DsHairlineDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.claude_chat_controls_this_chat), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
                Text(if (cost > 0) String.format(java.util.Locale.US, "$%.2f", cost) else "–", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(
                stringResource(R.string.claude_chat_controls_cost_is_what_this_chat_would_cost),
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
            )
        }
    }
}

/**
 * Asked before a chat with messages moves to another provider: the process restarts and the whole conversation is
 * sent again without cache. A new chat is the recommended way; switching anyway unlocks after a short delay.
 */
@Composable
fun ClaudeProviderSwitchDialog(backend: ClaudeChatBackend) {
    val sw by backend.pendingProviderSwitch.collectAsState()
    val pending = sw ?: return
    val running by backend.isCurrentChatActivelyRunning.collectAsState()
    var wait by remember(pending) { mutableStateOf(3) }
    LaunchedEffect(pending) {
        while (wait > 0) {
            delay(1_000)
            wait--
        }
    }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    DsConfirmDialog(
        title = stringResource(R.string.claude_chat_controls_switch_provider_in_this_chat),
        confirmLabel = stringResource(R.string.claude_chat_controls_start_a_new_chat_with_it),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { backend.startNewChatWithPendingModel() },
        onDismiss = { backend.cancelProviderSwitch() }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.claude_chat_controls_this_chat_runs_on_moving_it_to, pending.fromLabel.toString(), pending.toLabel.toString()), fontSize = 13.5.sp)
            Text(stringResource(R.string.claude_chat_controls_claude_code_is_stopped_and_started_again), fontSize = 13.sp, color = muted)
            Text(
                "• The whole conversation" + (pending.resendTokens?.let { " (about ${compactTokens(it)} tokens)" } ?: "") +
                    " is sent to the new provider again, without cache, so the next reply costs far more than usual.",
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = QuotaRed
            )
            Text(stringResource(R.string.claude_chat_controls_thinking_effort_and_auto_mode_may_not), fontSize = 13.sp, color = muted)
            Text(stringResource(R.string.claude_chat_controls_starting_a_new_chat_is_usually_the), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            DsButton(
                text = (if (running) "这条回复后切换" else "仍要切换") + if (wait > 0) " ($wait)" else "",
                onClick = { backend.confirmProviderSwitch() },
                kind = DsButtonKind.TEXT,
                enabled = wait == 0,
                contentColor = QuotaRed,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}


/** In place of the input in a subagent's chat: it can be read, not continued. */
@Composable
fun ReadOnlySubagentNote(agentType: String?, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(DsRoundedIcons.Branch, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = (agentType?.takeIf { it.isNotBlank() }?.let { "$it 子智能体" } ?: "子智能体") +
                    " · 只读。它服务于所属的会话，请到那里继续。",
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )
        }
    }
}


/**
 * "2 agents" with an active dot while some of this chat's subagents work, "0 agents" with a muted dot when none does.
 * Tapping lists them all; picking one opens its (read-only) chat.
 */
@Composable
fun ClaudeSubagentsControl(subagents: List<ai.antigem.domain.model.Conversation>, onOpen: (String) -> Unit) {
    val running = subagents.count { it.isRunning }
    val activeColor = MaterialTheme.colorScheme.onSurface
    val color = if (running > 0) activeColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(
            modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable { open = true },
            shape = RoundedCornerShape(14.dp),
            color = if (running > 0) activeColor.copy(alpha = 0.14f) else MaterialTheme.colorScheme.background,
            border = BorderStroke(1.dp, if (running > 0) activeColor.copy(alpha = 0.45f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
        ) {
            Row(Modifier.padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(7.dp).clip(androidx.compose.foundation.shape.CircleShape)
                        .background(if (running > 0) activeColor else MaterialTheme.colorScheme.onSurfaceVariant)
                        .border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), androidx.compose.foundation.shape.CircleShape)
                )
                Spacer(Modifier.width(5.dp))
                Text(if (running == 1) stringResource(R.string.claude_chat_controls_1_agent) else stringResource(R.string.claude_chat_controls_agents, running.toString()), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = color, maxLines = 1)
            }
        }
        DsAnchoredPopup(
            expanded = open,
            onDismissRequest = { open = false },
            maxMenuWidth = 340.dp
        ) {
            SubagentsMenuHeader(subagents.size, running)
            DsHairlineDivider()
            Spacer(Modifier.height(4.dp))
            subagentTree(subagents).forEach { row ->
                SubagentTreeRow(row) { open = false; onOpen(row.conv.id) }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

/** One row of the subagents tree: the subagent, how deep it is, and how many it started itself. */
private data class SubagentTreeItem(val conv: ai.antigem.domain.model.Conversation, val depth: Int, val children: Int)

/**
 * The chat's subagents as the side bar shows them: each under the chat or subagent that started it, newest first at
 * every level.
 */
private fun subagentTree(agents: List<ai.antigem.domain.model.Conversation>): List<SubagentTreeItem> {
    val ids = agents.mapTo(HashSet()) { it.id }
    val byParent = agents.groupBy { a -> a.parentConversationId?.takeIf { it in ids } }
    val out = ArrayList<SubagentTreeItem>()
    fun walk(parent: String?, depth: Int) {
        byParent[parent].orEmpty().sortedByDescending { it.createdAt }.forEach { c ->
            out += SubagentTreeItem(c, depth, byParent[c.id]?.size ?: 0)
            walk(c.id, depth + 1)
        }
    }
    walk(null, 0)
    return out
}

@Composable
private fun SubagentsMenuHeader(total: Int, running: Int) {
    val activeColor = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(DsRoundedIcons.Branch, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.claude_chat_controls_subagents), fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(6.dp))
        Text(
            "$total", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.clip(RoundedCornerShape(9.dp)).background(muted.copy(alpha = 0.08f)).padding(horizontal = 7.dp, vertical = 1.dp)
        )
        Spacer(Modifier.weight(1f))
        Row(
            Modifier.clip(RoundedCornerShape(10.dp))
                .background(if (running > 0) activeColor.copy(alpha = 0.14f) else muted.copy(alpha = 0.06f))
                .padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (running > 0) {
                Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(activeColor))
                Spacer(Modifier.width(5.dp))
            }
            Text(
                if (running > 0) stringResource(R.string.claude_chat_controls_running, running.toString()) else stringResource(R.string.claude_chat_controls_all_done),
                fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                color = if (running > 0) activeColor else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SubagentTreeRow(row: SubagentTreeItem, onClick: () -> Unit) {
    val a = row.conv
    val activeColor = MaterialTheme.colorScheme.onSurface
    val nested = row.depth > 0
    val guide = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val name = a.subagentRole?.takeIf { it.isNotBlank() } ?: a.title.ifBlank { "子智能体" }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            // the tree's guide lines: one per level above this row
            .drawBehind {
                for (i in 0 until row.depth) {
                    val x = (19 + i * 18).dp.toPx()
                    drawLine(guide, androidx.compose.ui.geometry.Offset(x, 0f), androidx.compose.ui.geometry.Offset(x, size.height), strokeWidth = 1.dp.toPx())
                }
            }
            .padding(start = (10 + row.depth * 18).dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box {
            Box(
                Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
                    .background(if (nested) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f) else AppColors.primary.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (nested) DsRoundedIcons.Branch else DsRoundedIcons.Agent, null,
                    tint = if (nested) MaterialTheme.colorScheme.onSurfaceVariant else AppColors.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
            if (a.isRunning) Box(
                Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-2).dp).size(9.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(1.5.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape).background(activeColor)
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                a.subagentTypeName?.takeIf { it.isNotBlank() }?.let { type ->
                    Text(
                        type, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 120.dp).clip(RoundedCornerShape(6.dp))
                            .background(AppColors.primary.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    if (a.isRunning) stringResource(R.string.claude_chat_controls_running_2) else stringResource(R.string.claude_chat_controls_done), fontSize = 11.sp,
                    fontWeight = if (a.isRunning) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (a.isRunning) activeColor else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (row.children > 0) {
                    Spacer(Modifier.width(6.dp))
                    Icon(DsRoundedIcons.Branch, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(11.dp))
                    Text("${row.children}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(subagentAge(a.updatedAt), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f))
        Icon(DsRoundedIcons.Right, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
    }
}

/** "now", "5m", "3h", "2d" (like the side bar). */
private fun subagentAge(ts: Long): String {
    if (ts <= 0) return ""
    val mins = (System.currentTimeMillis() - ts).coerceAtLeast(0) / 60_000
    return when {
        mins < 1 -> "刚刚"
        mins < 60 -> "${mins}分钟"
        mins < 60 * 24 -> "${mins / 60}小时"
        else -> "${mins / (60 * 24)}天"
    }
}
