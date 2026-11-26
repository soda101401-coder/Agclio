package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.ui.agents.AgentMark
import ai.antigem.ui.settings.SettingsSegments
import ai.antigem.ui.settings.SettingsSwitch
import androidx.compose.foundation.lazy.itemsIndexed
import ai.antigem.ui.models.modelMatches
import ai.antigem.ui.models.PillWindowRow
import ai.antigem.ui.models.GroupMoveButton
import ai.antigem.ui.models.EditGroupsBanner
import ai.antigem.ui.models.EditGroupsAction
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.ModelChoiceGroupLabel
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeChatBackend
import ai.antigem.data.agent.claude.contextLabel
import ai.antigem.data.agent.claude.thinkingLabel
import ai.antigem.data.agent.claude.ClaudePreferences
import ai.antigem.data.agent.claude.ClaudeQuotaGroups
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.ui.agents.SheetSectionLabel
import ai.antigem.ui.components.ClaudeAccent
import kotlinx.coroutines.delay

/** Accent of the model sheet's n-th plan group: Claude's own for "All models", then one hue per model limit. */
private fun claudeGroupColor(index: Int): Color = when (index) {
    0 -> ClaudeAccent
    1 -> Color(0xFF8E6CEF)
    2 -> Color(0xFF14B8A6)
    else -> Color(0xFFE0A100)
}

private fun compactTokens(n: Long): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1000 -> "${n / 1000}k"
    else -> n.toString()
}

/**
 * Claude chat controls shown above the input: permission mode, effort, thinking, and the live indicators
 * (prompt-cache timer, context window, plan usage).
 */
@Composable
fun ClaudeControlsStrip(
    backend: ClaudeChatBackend,
    prefs: ClaudePreferences,
    modifier: Modifier = Modifier,
    /** Subagents this chat started (and theirs), newest first: the agents chip, shown once there is one. */
    subagents: List<ai.antigem.domain.model.Conversation> = emptyList(),
    /** Opens a subagent's chat (Back returns here). */
    onOpenSubagent: (String) -> Unit = {}
) {
    val mode by backend.permissionMode.collectAsState()
    val effort by backend.effort.collectAsState()
    val thinking by backend.thinkingEnabled.collectAsState()
    val cache by backend.cacheInfo.collectAsState()
    val context by backend.contextUsage.collectAsState()
    val limits by backend.rateLimits.collectAsState()
    val modelInfos by backend.modelInfos.collectAsState()
    val selectedModel by backend.selectedModelId.collectAsState()
    val appliedEffort by backend.appliedEffort.collectAsState()
    val androidContext = androidx.compose.ui.platform.LocalContext.current
    // a control the CLI refused is reverted; say why
    LaunchedEffect(Unit) {
        backend.controlMessages.collect { android.widget.Toast.makeText(androidContext, it, android.widget.Toast.LENGTH_LONG).show() }
    }

    // a custom provider's model has none of Claude's model options
    val custom = ClaudeChatBackend.providerOf(selectedModel).isNotEmpty()
    val info = if (custom) null else modelInfos.find { it.value == selectedModel } ?: modelInfos.firstOrNull()
    var modeMenu by remember { mutableStateOf(false) }
    var effortMenu by remember { mutableStateOf(false) }
    var showContext by remember { mutableStateOf(false) }
    var showCache by remember { mutableStateOf(false) }

    // re-evaluate the cache timer every 30 s
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // permission mode
        ControlChip(
            text = permissionModeLabel(mode),
            icon = permissionModeIcon(mode),
            color = permissionModeColor(mode),
            highlighted = mode != "default",
            onClick = { modeMenu = true }
        )

        // effort
        val levels = info?.supportedEffortLevels.orEmpty()
        if (levels.isNotEmpty()) {
            ControlChip(
                // "Default" shows the level the process really runs when the CLI reported it
                text = stringResource(R.string.claude_chat_controls_effort_chip, effortLabel(effort)) + if (effort == null && appliedEffort != null) " (${effortLabel(appliedEffort)})" else "",
                icon = Icons.Outlined.Speed,
                color = if (effort != null) ClaudeAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                highlighted = effort != null,
                onClick = { effortMenu = true }
            )
        }

        // this chat's subagents: how many are working now; tap for the list
        if (subagents.isNotEmpty()) SubagentsChip(subagents, onOpenSubagent)

        // thinking
        ControlChip(
            text = if (thinking) stringResource(R.string.claude_chat_controls_thinking) else stringResource(R.string.claude_chat_controls_no_thinking),
            icon = Icons.Outlined.Lightbulb,
            color = if (thinking) ClaudeAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            highlighted = thinking,
            onClick = { backend.setThinking(!thinking) }
        )

        // prompt cache
        cache?.let { c ->
            val left = c.anchorMs + c.ttlMs - now
            val warm = !c.compacted && c.ttlMs > 0 && left > 0
            ControlChip(
                text = if (warm) stringResource(R.string.claude_chat_controls_cache_m, (((left + 59_999) / 60_000)).toString()) else stringResource(R.string.claude_chat_controls_cache_cold),
                icon = Icons.Outlined.Timer,
                color = if (warm) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                onClick = { showCache = true }
            )
        }


        // context window
        context?.let { ctx ->
            val pct = ctx.percentage
            ControlChip(
                text = stringResource(R.string.claude_chat_controls_context, (pct.toInt()).toString()),
                icon = Icons.Outlined.DataUsage,
                color = usageColor(pct / 100.0),
                onClick = { showContext = true }
            )
        }

        // plan usage (live), only for Claude's own models
        limits["five_hour"]?.takeIf { !custom }?.let { w ->
            ControlChip(text = stringResource(R.string.claude_chat_controls_5h, ((w.utilization * 100).toInt()).toString()), icon = Icons.Outlined.Bolt, color = usageColor(w.utilization))
        }
    }

    if (modeMenu) {
        val autoSupported = !custom && info?.supportsAutoMode != false
        ClaudePermissionModeSheet(
            current = mode,
            modes = ClaudeChatBackend.PERMISSION_MODES.filter { (value, _) -> value != "auto" || autoSupported },
            note = if (autoSupported) {
                "Auto 只在有风险的操作时询问。想少弹几次又不想丢掉检查，可以在 设置 → Claude Code → 权限 里打开沙盒命令。"
            } else {
                "这个模型没有 Auto 模式；用它发起的会话会以手动模式开始。"
            },
            onSelect = { backend.setPermissionMode(it) },
            onDismiss = { modeMenu = false }
        )
    }
    if (effortMenu) {
        ClaudeEffortSheet(
            levels = info?.supportedEffortLevels.orEmpty(),
            current = effort,
            onSelect = { backend.setEffort(it) },
            onDismiss = { effortMenu = false }
        )
    }

    if (showContext) ClaudeContextDialog(backend) { showContext = false }

    if (showCache) {
        val c = cache
        AlertDialog(
            onDismissRequest = { showCache = false },
            title = { Text(stringResource(R.string.claude_chat_controls_prompt_cache), fontWeight = FontWeight.Bold) },
            text = {
                val left = c?.let { it.anchorMs + it.ttlMs - now } ?: 0
                Text(
                    when {
                        c == null -> stringResource(R.string.claude_chat_controls_no_cache_information_yet)
                        c.compacted -> stringResource(R.string.claude_chat_controls_the_conversation_was_compacted_so_your_next)
                        left > 0 -> "缓存是热的，还剩约 ${(left + 59_999) / 60_000} 分钟（${if (c.ttlMs >= 3_600_000) "1 小时" else "5 分钟"}缓存）。" +
                            "过期前发送的消息会复用它，花费更少。"
                        else -> stringResource(R.string.claude_chat_controls_the_prompt_cache_has_likely_expired_so, (compactTokens(c.recacheTokens)).toString())
                    },
                    fontSize = 13.5.sp
                )
            },
            confirmButton = { TextButton(onClick = { showCache = false }) { Text("知道了") } }
        )
    }
}

/** Model picker for Claude chats: CLI models, effort per model, thinking, fast mode, plan usage. */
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
    val effort by backend.effort.collectAsState()
    val thinking by backend.thinkingEnabled.collectAsState()
    val fast by backend.fastModeState.collectAsState()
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
        onRefresh = {
            backend.refreshInfo(force = true)
            account.refreshUsage(force = true, recheckSignIn = true)
        },
        actions = {
            if (planGroups.size > 1) EditGroupsAction(editingGroups, ClaudeAccent) { editingGroups = !editingGroups }
        }
    ) { query, noMatches ->
        if (active != null) item("active") {
            ModelChoiceMessage(stringResource(R.string.claude_chat_controls_this_chat_is_running, active.toString()))
        }
        if (editingGroups) item("edit") { EditGroupsBanner(ClaudeAccent) { editingGroups = false } }
        else if (planGroups.any { it.fiveHour != null }) item("pill-window") {
            PillWindowRow(pillWindow, ClaudeAccent) { ModelGroupPrefs.setPillWindow(QuotaAgent.CLAUDE, it) }
        }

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
                        onSelect = { backend.selectModel(value); onDismiss() },
                        enabled = !editingGroups,
                        leading = { AgentMark(AgentKind.CLAUDE, size = 24.dp) },
                        extra = if (editingGroups) {
                            {
                                GroupMoveButton(
                                    current = group,
                                    automatic = ClaudeQuotaGroups.autoGroup(value, name, planGroups),
                                    isMoved = planGroups.any { it.id == groupOverrides[value] },
                                    groups = planGroups,
                                    accent = claudeGroupColor(i),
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
                        onSelect = { backend.selectModel(value); onDismiss() },
                        warning = ctxLabel == null
                    )
                }
            }
        }

        if (first && query.isNotEmpty()) item("no-matches") { ModelChoiceMessage(noMatches) }
        if (query.isEmpty()) item("reasoning") {
            Column(Modifier.padding(top = 24.dp)) {
                val info = models.find { it.value == selected }
                val levels = info?.supportedEffortLevels.orEmpty()
                if (levels.isNotEmpty()) {
                    SheetSectionLabel(
                        stringResource(R.string.claude_mode_sheets_effort),
                        trailing = stringResource(R.string.claude_chat_controls_effort_trailing)
                    )
                    val xhighLabel = stringResource(R.string.claude_ui_kit_effort_xhigh)
                    val xhighShort = stringResource(R.string.claude_ui_kit_effort_xhigh_short)
                    SettingsSegments(
                        options = (listOf<String?>(null) + levels).map { it to effortLabel(it).replace(xhighLabel, xhighShort) },
                        selected = effort,
                        onSelect = { backend.setEffort(it) }
                    )
                }

                SheetSectionLabel(stringResource(R.string.claude_chat_controls_reasoning))
                Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Lightbulb, null, tint = if (thinking) ClaudeAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                                Text(stringResource(R.string.claude_chat_controls_thinking), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text(stringResource(R.string.claude_chat_controls_reason_before_answering_shown_as_a_summary), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                            }
                            SettingsSwitch(checked = thinking, onCheckedChange = { backend.setThinking(it) })
                        }
                        if (info?.supportsFastMode == true) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                            Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Bolt, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.claude_chat_controls_fast_mode, (fast.replaceFirstChar { it.uppercase() }).toString()), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text(stringResource(R.string.claude_chat_controls_send_fast_in_the_chat_to_toggle), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Context window usage of the open chat (the `/context` command). */
@Composable
fun ClaudeContextDialog(backend: ClaudeChatBackend, onDismiss: () -> Unit) {
    val ctx by backend.contextUsage.collectAsState()
    LaunchedEffect(Unit) { backend.refreshContextUsage() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.claude_chat_controls_context_window), fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val c = ctx
                if (c == null) {
                    Text(stringResource(R.string.claude_chat_controls_context_usage_shows_once_this_chat_has), fontSize = 13.sp)
                } else {
                    Text(stringResource(R.string.claude_chat_controls_of_tokens_used, (compactTokens(c.totalTokens)).toString(), (compactTokens(c.maxTokens)).toString(), (c.percentage.toInt()).toString()), fontSize = 13.sp)
                    UsageBar(stringResource(R.string.claude_chat_controls_used), c.percentage / 100.0, null)
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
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
        },
        confirmButton = { TextButton(onClick = { backend.refreshContextUsage() }) { Text(stringResource(R.string.agent_sheet_ui_refresh)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.accounts_ui_close)) } }
    )
}

/** Plan limits and this chat's cost (the `/usage` command). */
@Composable
fun ClaudeUsageDialog(account: ClaudeAccountManager, backend: ClaudeChatBackend, onDismiss: () -> Unit) {
    val usage by account.usage.collectAsState()
    val status by account.status.collectAsState()
    val live by backend.rateLimits.collectAsState()
    val cost by backend.sessionCost.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    // usage and cost are shown for Claude's own models only (a provider's cost from the CLI is a guess)
    if (ClaudeChatBackend.providerOf(selected).isNotEmpty()) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.claude_chat_controls_usage), fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    stringResource(R.string.claude_chat_controls_custom_provider_usage_note, backend.modelLabel(selected)),
                    fontSize = 13.sp
                )
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.accounts_ui_close)) } }
        )
        return
    }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        account.refreshUsage(force = true)
        delay(1_500)
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(stringResource(R.string.claude_chat_controls_usage), fontWeight = FontWeight.Bold)
                val plan = (usage?.subscription_type ?: status?.auth?.subscriptionType)?.let { ai.antigem.ui.agents.claudePlanLabel(it) }
                Text(
                    listOfNotNull("Claude Code", plan?.let { stringResource(R.string.claude_chat_controls_plan_suffix, it) }).joinToString(" · "),
                    fontSize = 12.sp,
                    color = ClaudeAccent
                )
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                    loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = ClaudeAccent)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.claude_chat_controls_loading_plan_usage), fontSize = 13.sp)
                    }
                    usage != null && !usage!!.rate_limits_available ->
                        Text(stringResource(R.string.claude_chat_controls_plan_limits_do_not_apply_to_this), fontSize = 13.sp)
                    else -> Text(stringResource(R.string.claude_chat_controls_plan_usage_is_not_available_right_now), fontSize = 13.sp)
                }
                HorizontalDivider()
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
        },
        confirmButton = { TextButton(onClick = { account.refreshUsage(force = true) }) { Text(stringResource(R.string.agent_sheet_ui_refresh)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.accounts_ui_close)) } }
    )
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
    AlertDialog(
        onDismissRequest = { backend.cancelProviderSwitch() },
        title = { Text(stringResource(R.string.claude_chat_controls_switch_provider_in_this_chat), fontWeight = FontWeight.Bold) },
        text = {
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
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Button(
                    onClick = { backend.startNewChatWithPendingModel() },
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeAccent)
                ) { Text(stringResource(R.string.claude_chat_controls_start_a_new_chat_with_it)) }
                TextButton(onClick = { backend.cancelProviderSwitch() }) { Text(stringResource(R.string.accounts_ui_cancel)) }
                TextButton(onClick = { backend.confirmProviderSwitch() }, enabled = wait == 0) {
                    Text(
                        (if (running) "这条回复后切换" else "仍要切换") + if (wait > 0) " ($wait)" else "",
                        color = if (wait == 0) QuotaRed else QuotaRed.copy(alpha = 0.4f),
                        fontSize = 12.5.sp
                    )
                }
            }
        }
    )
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
            Icon(Icons.Outlined.AccountTree, null, tint = ClaudeAccent, modifier = Modifier.size(16.dp))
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
 * "2 agents" with a green dot while some of this chat's subagents work, "0 agents" with a white dot when none does.
 * Tapping lists them all; picking one opens its (read-only) chat.
 */
@Composable
private fun SubagentsChip(subagents: List<ai.antigem.domain.model.Conversation>, onOpen: (String) -> Unit) {
    val running = subagents.count { it.isRunning }
    val green = ai.antigem.theme.AppColors.success
    val color = if (running > 0) green else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(
            modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable { open = true },
            shape = RoundedCornerShape(14.dp),
            color = if (running > 0) green.copy(alpha = 0.14f) else MaterialTheme.colorScheme.background,
            border = BorderStroke(1.dp, if (running > 0) green.copy(alpha = 0.45f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
        ) {
            Row(Modifier.padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(7.dp).clip(androidx.compose.foundation.shape.CircleShape)
                        .background(if (running > 0) green else Color.White)
                        .border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), androidx.compose.foundation.shape.CircleShape)
                )
                Spacer(Modifier.width(5.dp))
                Text(if (running == 1) stringResource(R.string.claude_chat_controls_1_agent) else stringResource(R.string.claude_chat_controls_agents, running.toString()), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = color, maxLines = 1)
            }
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
            modifier = Modifier.widthIn(min = 270.dp, max = 340.dp)
        ) {
            SubagentsMenuHeader(subagents.size, running)
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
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
    val green = ai.antigem.theme.AppColors.success
    val muted = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Filled.CallSplit, null, tint = ClaudeAccent, modifier = Modifier.size(16.dp))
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
                .background(if (running > 0) green.copy(alpha = 0.14f) else muted.copy(alpha = 0.06f))
                .padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (running > 0) {
                Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(green))
                Spacer(Modifier.width(5.dp))
            }
            Text(
                if (running > 0) stringResource(R.string.claude_chat_controls_running, running.toString()) else stringResource(R.string.claude_chat_controls_all_done),
                fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                color = if (running > 0) green else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SubagentTreeRow(row: SubagentTreeItem, onClick: () -> Unit) {
    val a = row.conv
    val green = ai.antigem.theme.AppColors.success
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
                    .background(if (nested) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f) else ClaudeAccent.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (nested) Icons.AutoMirrored.Filled.CallSplit else Icons.Outlined.SmartToy, null,
                    tint = if (nested) MaterialTheme.colorScheme.onSurfaceVariant else ClaudeAccent,
                    modifier = Modifier.size(16.dp)
                )
            }
            if (a.isRunning) Box(
                Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-2).dp).size(9.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(1.5.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape).background(green)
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
                        type, fontSize = 10.5.sp, color = ClaudeAccent, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 120.dp).clip(RoundedCornerShape(6.dp))
                            .background(ClaudeAccent.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    if (a.isRunning) stringResource(R.string.claude_chat_controls_running_2) else stringResource(R.string.claude_chat_controls_done), fontSize = 11.sp,
                    fontWeight = if (a.isRunning) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (a.isRunning) green else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (row.children > 0) {
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.AutoMirrored.Filled.CallSplit, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(11.dp))
                    Text("${row.children}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(subagentAge(a.updatedAt), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f))
        Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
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
