package ai.antigem.ui.codex

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsButtonKind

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexPending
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
import kotlinx.serialization.json.JsonObject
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
                val nativeActions = p.commandDecisions?.map { decision ->
                    val scalar = (decision as? JsonPrimitive)?.contentOrNull
                    val objectDecision = decision as? JsonObject
                    val execRule = objectDecision?.o("acceptWithExecpolicyAmendment")?.a("execpolicy_amendment")
                    val networkRule = objectDecision?.o("applyNetworkPolicyAmendment")?.o("network_policy_amendment")
                    val label = when {
                        scalar == "accept" -> context.getString(R.string.codex_chat_ui_allow)
                        scalar == "acceptForSession" -> context.getString(R.string.codex_chat_ui_allow_for_session)
                        scalar == "decline" -> "拒绝并继续任务"
                        scalar == "cancel" -> "拒绝并中断任务"
                        execRule != null -> context.getString(R.string.codex_chat_ui_always_allow_rule,
                            execRule.joinToString(" ") { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() })
                        networkRule?.str("action") == "allow" -> "始终允许访问 ${networkRule.str("host").orEmpty()}"
                        networkRule?.str("action") == "deny" -> "始终禁止访问 ${networkRule.str("host").orEmpty()}"
                        else -> scalar ?: decision.toString()
                    }
                    val kind = when {
                        scalar == "accept" -> DsButtonKind.PRIMARY
                        scalar == "decline" || scalar == "cancel" || networkRule?.str("action") == "deny" -> DsButtonKind.DANGER
                        else -> DsButtonKind.SECONDARY
                    }
                    ApprovalChoice(label) { backend.replyCommandDecision(p.key, decision) } to kind
                }
                ApprovalItem(
                    key = p.key,
                    agent = AgentKind.CODEX,
                    icon = if (network != null) DsRoundedIcons.Globe else DsRoundedIcons.Terminal,
                    title = if (network != null) context.getString(R.string.codex_chat_ui_allow_network_access) else context.getString(R.string.codex_chat_ui_run_command),
                    subtitle = network?.let { "${it.str("protocol").orEmpty()} ${it.str("host").orEmpty()}".trim() } ?: prm.str("cwd"),
                    preview = command.takeIf { it.isNotBlank() }?.let { "$ $it" },
                    reason = reason,
                    primary = nativeActions?.firstOrNull()?.first ?: ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { backend.approve(p.key) },
                    nativeActions = nativeActions,
                    always = if (nativeActions != null) emptyList() else buildList {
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
                icon = DsRoundedIcons.Edit,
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
                icon = DsRoundedIcons.Lock,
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
                icon = DsRoundedIcons.Extensions,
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
                icon = DsRoundedIcons.Security,
                title = context.getString(R.string.codex_chat_ui_allow_this),
                subtitle = p.method,
                reason = reason,
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { backend.approve(p.key) },
                onDeny = deny
            )
        }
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
    val tierCatalog by backend.nativeServiceTiers.collectAsState()
    val tierChoice by backend.nativeServiceTierChoice.collectAsState()
    val refreshing by backend.isRefreshingModels.collectAsState()
    val error by backend.modelsError.collectAsState()
    val limits by backend.chatRateLimits.collectAsState()
    val conversation by backend.currentConversation.collectAsState()
    val conversationId = conversation?.id
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    suspend fun refreshFocusedLimits() {
        if (backend.currentConversation.value?.id != conversationId) return
        if (conversationId != null && backend.nativeRuntimeId(conversationId) != null)
            backend.refreshFocusedNativeAccount(conversationId)
        else backend.refreshRateLimits()
    }
    LaunchedEffect(backend, conversationId) {
        backend.refreshModels()
        refreshFocusedLimits()
    }
    val windows = remember(limits) { codexQuotaWindows(limits) }

    ModelChoiceSheet(onDismiss, refreshing, modelCount = models.size, onRefresh = {
        backend.refreshModels()
        scope.launch { refreshFocusedLimits() }
    }) { query, noMatches, choose ->
        if (error != null) item("error") { ModelChoiceMessage(error.orEmpty(), error = true) }
        val shown = models.filter { modelMatches(query, "Codex", it.displayName, it.id, it.description) }
        if (shown.isNotEmpty()) {
            item("quota") {
                val title = stringResource(R.string.codex_chat_ui_all_models)
                ModelChoiceGroupLabel(title, shown.size, first = true, windows = windows)
            }
            itemsIndexed(shown, key = { _, model -> "model:${model.id}" }, contentType = { _, _ -> "model" }) { index, model ->
                ModelChoiceRow(
                    model.displayName + if (model.isDefault) stringResource(R.string.codex_chat_ui_default_suffix) else "",
                    model.description, index, shown.size, model.id == selected,
                    onSelect = {
                        choose {
                            if (backend.currentConversation.value?.id == conversationId &&
                                backend.availableModels.value.any { it.id == model.id }) backend.selectModel(model.id)
                        }
                    },
                    leading = { ai.antigem.ui.components.ProviderBrandLogo(providerId = "openai", size = 24.dp) }
                )
            }
        } else if (error == null) {
            item("empty") {
                ModelChoiceMessage(if (query.isNotEmpty()) noMatches else stringResource(R.string.main_ui_no_models_loaded))
            }
        }
        if (query.isBlank()) tierCatalog[selected]?.let { tiers ->
            item("native-tier-heading") {
                ModelChoiceMessage("下一次手动轮次的服务档位（队列与 Goals 仍跟随会话设置）")
            }
            val options = backend.serviceTierOptions(tiers)
            itemsIndexed(options, key = { _, option -> "service-tier:${option.id}" }) { index, option ->
                ModelChoiceRow(option.name, option.description, index, options.size,
                    selected = option.id == tierChoice?.takeIf { it.conversationId == conversationId && it.modelId == selected }?.tierId.orEmpty(),
                    enabled = !refreshing,
                    onSelect = {
                        if (backend.currentConversation.value?.id == conversationId && backend.selectedModelId.value == selected)
                            backend.selectNativeServiceTier(option.id.ifBlank { null })
                    },
                    warning = option.id.isNotBlank() && option.id != "default" && option.id != "flex")
            }
        }
        item("account") {
            ModelChoiceAction(stringResource(R.string.codex_chat_ui_codex_account_and_settings), DsRoundedIcons.Settings) {
                onDismiss()
                onOpenSettings()
            }
        }
    }
}
