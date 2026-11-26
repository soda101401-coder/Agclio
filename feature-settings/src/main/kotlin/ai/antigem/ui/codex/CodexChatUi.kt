package ai.antigem.ui.codex

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.models.modelMatches
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.ModelChoiceGroupLabel
import ai.antigem.ui.models.ModelChoiceAction
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.components.ProviderBrandLogo
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexPending
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.data.agent.codex.CodexTranscript
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Codex's approval requests as approval-panel items: allow once, allow for the rest of the session (or always allow
 * the command prefix Codex suggests), or deny with an optional note that Codex gets right away. [messages]: the chat,
 * where a file change's diff is (its request does not carry it).
 */
fun codexApprovalItems(context: android.content.Context, pending: List<CodexPending>, backend: CodexChatBackend, messages: List<ChatMessage>): List<ApprovalItem> =
    pending.map { p ->
        val prm = p.params
        val tool = p.itemId?.let { id -> CodexTranscript.safeId(id) }?.let { id -> messages.asReversed().firstNotNullOfOrNull { m -> m.toolCalls.firstOrNull { it.id == id } } }
        val reason = prm.str("reason")
        val deny: (String?) -> Unit = { backend.deny(p.key, it) }
        when (p.method) {
            "item/commandExecution/requestApproval", "execCommandApproval" -> {
                val network = prm.o("networkApprovalContext")
                val command = prm.str("command")?.let { CodexTranscript.unwrapShell(it) }
                    ?: prm.a("command")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(" ")
                    ?: tool?.command.orEmpty()
                val rule = prm.a("proposedExecpolicyAmendment")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                ApprovalItem(
                    key = p.key,
                    agent = AgentKind.CODEX,
                    icon = if (network != null) Icons.Outlined.Language else Icons.Outlined.Terminal,
                    title = if (network != null) context.getString(R.string.codex_chat_ui_allow_network_access) else context.getString(R.string.codex_chat_ui_run_command),
                    subtitle = network?.let { "${it.str("protocol").orEmpty()} ${it.str("host").orEmpty()}".trim() } ?: prm.str("cwd"),
                    preview = command.takeIf { it.isNotBlank() }?.let { "$ $it" },
                    reason = reason,
                    primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { backend.approve(p.key) },
                    always = buildList {
                        add(ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_for_session), context.getString(R.string.codex_chat_ui_asks_again_after_restart)) { backend.approve(p.key, always = true) })
                        if (rule.isNotEmpty()) add(ApprovalChoice(context.getString(R.string.codex_chat_ui_always_allow_rule, rule.joinToString(" ")), context.getString(R.string.codex_chat_ui_saves_this_rule)) { backend.approveRule(p.key) })
                    },
                    denyPlaceholder = context.getString(R.string.codex_chat_ui_deny_placeholder),
                    onDeny = deny
                )
            }
            "item/fileChange/requestApproval", "applyPatchApproval" -> ApprovalItem(
                key = p.key,
                agent = AgentKind.CODEX,
                icon = Icons.Outlined.EditNote,
                title = context.getString(R.string.codex_chat_ui_change_files),
                subtitle = tool?.command,
                target = prm.str("grantRoot")?.let { context.getString(R.string.codex_chat_ui_write_access_to, it) },
                preview = tool?.output?.takeIf { it.isNotBlank() }?.lines()?.take(80)?.joinToString("\n") { line ->
                    // the panel colors "+ " / "- " lines
                    when {
                        line.startsWith("+") && !line.startsWith("+ ") -> "+ " + line.drop(1)
                        line.startsWith("-") && !line.startsWith("- ") -> "- " + line.drop(1)
                        else -> line
                    }
                },
                reason = reason,
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { backend.approve(p.key) },
                always = listOf(ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_edits_for_session), context.getString(R.string.codex_chat_ui_asks_again_after_restart)) { backend.approve(p.key, always = true) }),
                denyPlaceholder = context.getString(R.string.codex_chat_ui_deny_placeholder),
                onDeny = deny
            )
            "item/permissions/requestApproval" -> ApprovalItem(
                key = p.key,
                agent = AgentKind.CODEX,
                icon = Icons.Outlined.Lock,
                title = context.getString(R.string.codex_chat_ui_grant_more_access),
                subtitle = prm.str("cwd"),
                preview = prm.o("permissions")?.toString(),
                reason = reason,
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_for_turn)) { backend.approve(p.key) },
                always = listOf(ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_for_session)) { backend.approve(p.key, always = true) }),
                onDeny = deny
            )
            "mcpServer/elicitation/request" -> ApprovalItem(
                key = p.key,
                agent = AgentKind.CODEX,
                icon = Icons.Outlined.Extension,
                title = prm.str("title") ?: context.getString(R.string.codex_chat_ui_mcp_server_asks, prm.str("serverName") ?: context.getString(R.string.codex_chat_ui_mcp_server_default)),
                subtitle = prm.str("serverName"),
                target = prm.str("url"),
                reason = prm.str("message") ?: prm.str("description"),
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_continue)) { backend.approve(p.key) },
                onDeny = deny
            )
            else -> ApprovalItem(
                key = p.key,
                agent = AgentKind.CODEX,
                icon = Icons.Outlined.Shield,
                title = context.getString(R.string.codex_chat_ui_allow_this),
                subtitle = p.method,
                reason = reason,
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { backend.approve(p.key) },
                onDeny = deny
            )
        }
    }

@Composable
fun codexModeLabel(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_read_only)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_ask_first)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_full_access)
    else -> stringResource(R.string.adb_connect_screen_auto)
}

@Composable
fun codexModeDescription(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_reads_the_project_asks_before_changing_files_or_running_an)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_edits_files_in_the_project_asks_before_running_commands_ex)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_no_sandbox_and_no_questions_codex_can_change_anything_and)
    else -> stringResource(R.string.agent_permission_codex_s_default_edits_and_runs_commands_inside_the_project)
}

@Composable
fun codexModeColor(mode: String): androidx.compose.ui.graphics.Color = when (mode) {
    CodexPreferences.MODE_FULL -> ai.antigem.theme.AppColors.warning
    CodexPreferences.MODE_READ_ONLY -> ai.antigem.theme.AppColors.accentTeal
    else -> AppColors.primary
}

fun codexModeIcon(mode: String): ImageVector = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> Icons.Outlined.Lock
    CodexPreferences.MODE_ASK -> Icons.Outlined.PanTool
    CodexPreferences.MODE_FULL -> Icons.Outlined.WarningAmber
    else -> Icons.Outlined.VerifiedUser
}

fun codexQuotaWindows(limits: ai.antigem.data.agent.codex.CodexRateLimits?): List<ai.antigem.domain.model.QuotaWindowUi> =
    listOfNotNull(limits?.primary, limits?.secondary).map { w ->
        val label = w.windowMinutes?.let { m ->
            when {
                m >= 60 * 24 -> "${m / (60 * 24)}天"
                m >= 60 -> "${m / 60}小时"
                else -> "${m}分钟"
            }
        } ?: "额度"
        ai.antigem.domain.model.QuotaWindowUi(
            label = label,
            remaining = (1f - (w.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f),
            resetIso = w.resetsAt?.let { secs ->
                java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(secs * 1000))
            }
        )
    }

/** Codex's model picker, with the account's shared quota above the available models. */
@Composable
fun CodexModelSheet(backend: CodexChatBackend, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val effort by backend.effort.collectAsState()
    var expandedModelId by remember(selected) { mutableStateOf(selected) }
    val refreshing by backend.isRefreshingModels.collectAsState()
    val error by backend.modelsError.collectAsState()
    val limits by backend.rateLimits.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(backend) {
        backend.refreshModels()
        backend.refreshRateLimits()
    }
    val windows = remember(limits) { codexQuotaWindows(limits) }

    ModelChoiceSheet(onDismiss, refreshing, onRefresh = {
        backend.refreshModels()
        scope.launch { backend.refreshRateLimits() }
    }) { query, noMatches ->
        if (error != null) item("error") { ModelChoiceMessage(error.orEmpty(), error = true) }
        val shown = models.filter { modelMatches(query, "Codex", it.displayName, it.id, it.description) }
        if (shown.isNotEmpty()) {
            item("quota") {
                val title = stringResource(R.string.codex_chat_ui_all_models)
                ModelChoiceGroupLabel(title, shown.size, first = true, windows = windows)
            }
            itemsIndexed(shown, key = { _, model -> "model:${model.id}" }, contentType = { _, _ -> "model" }) { index, model ->
                val efforts = backend.effortsOf(model.id).distinct()
                val expanded = efforts.isNotEmpty() && (expandedModelId == model.id || model.id == selected)
                ModelChoiceRow(
                    model.displayName + if (model.isDefault) stringResource(R.string.codex_chat_ui_default_suffix) else "",
                    model.description, index, shown.size, model.id == selected,
                    onSelect = {
                        if (efforts.isNotEmpty() && !expanded) {
                            expandedModelId = model.id
                        } else {
                            backend.selectModel(model.id)
                            onDismiss()
                        }
                    },
                    expandable = efforts.isNotEmpty(),
                    expanded = expanded,
                    leading = { ProviderBrandLogo(providerId = "openai", size = 24.dp) },
                    extra = if (expanded) {
                        {
                            CodexModelEffortSelector(
                                efforts = efforts,
                                selected = effort.takeIf { model.id == selected }.orEmpty(),
                                onSelect = { next ->
                                    backend.selectModel(model.id)
                                    backend.selectEffort(next)
                                },
                                onSettled = onDismiss
                            )
                        }
                    } else null
                )
            }
        } else if (error == null) {
            item("empty") {
                ModelChoiceMessage(if (query.isNotEmpty()) noMatches else stringResource(R.string.main_ui_no_models_loaded))
            }
        }
        item("account") {
            ModelChoiceAction(stringResource(R.string.codex_chat_ui_codex_account_and_settings), Icons.Outlined.Settings) {
                onDismiss()
                onOpenSettings()
            }
        }
    }
}


/** Model-specific native effort selector; preserve complete labels at normal font size. */
@Composable
private fun CodexModelEffortSelector(
    efforts: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    onSettled: () -> Unit
) {
    val options = remember(efforts) { efforts.map { DsSegmentOption(it, it.replaceFirstChar { c -> c.uppercase() }) } }
    if (options.isEmpty()) return
    val style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val inset = 3.dp
        val spacing = 2.dp
        val minWidths = options.map {
            measurer.measure(AnnotatedString(it.label), style = style, maxLines = 1, softWrap = false).size.width +
                with(density) { 5.dp.roundToPx() * 2 }
        }
        val available = with(density) {
            (constraints.maxWidth - inset.roundToPx() * 2 - spacing.roundToPx() * (options.size - 1)).coerceAtLeast(0)
        }
        val scroll = minWidths.sum() > available
        val equal = !scroll && (minWidths.maxOrNull() ?: 0) <= available / options.size
        val baseWidths = if (equal) List(options.size) { 0 } else minWidths
        val remainder = (available - baseWidths.sum()).coerceAtLeast(0)
        val widths = options.mapIndexed { i, option ->
            option.value to (baseWidths[i] + remainder / options.size + if (i < remainder % options.size) 1 else 0)
        }.toMap()
        DsSlidingSelector(
            options = options,
            selected = selected,
            onSelect = onSelect,
            onSelectionSettled = { onSettled() },
            modifier = if (scroll) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier.fillMaxWidth(),
            style = DsSlidingSelectorStyle.HighContrast,
            contentPadding = PaddingValues(inset),
            itemSpacing = spacing,
            itemContentPadding = PaddingValues(vertical = 6.dp),
            minItemHeight = 36.dp,
            textStyle = style
        ) { option, _, contentColor ->
            Box(Modifier.width(with(density) { widths.getValue(option.value).toDp() }), contentAlignment = Alignment.Center) {
                Text(option.label, color = contentColor, style = style, maxLines = 1, softWrap = false)
            }
        }
    }
}
