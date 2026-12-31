package com.agclio.ui.codex

import com.agclio.core.resources.R
import com.agclio.ui.models.ModelChoiceTools
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.codex.CodexPending
import com.agclio.data.agent.codex.codexApprovalDecision
import com.agclio.data.agent.codex.codexApprovalReply
import com.agclio.data.agent.codex.codexApprovalRuleReply
import com.agclio.data.agent.codex.CodexTranscript
import com.agclio.data.agent.opencode.a
import com.agclio.data.agent.opencode.o
import com.agclio.data.agent.opencode.str
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.ui.agents.ApprovalChoice
import com.agclio.ui.agents.ApprovalItem
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.models.ModelChoiceGroupLabel
import com.agclio.ui.models.ModelChoiceMessage
import com.agclio.ui.models.ModelChoiceRow
import com.agclio.ui.models.ModelChoiceSheet
import com.agclio.ui.models.modelMatches
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import android.content.res.Resources
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Codex's approval requests as approval-panel items: allow once, allow for the rest of the session (or always allow
 * the command prefix Codex suggests), or deny with an optional note that Codex gets right away. [messages]: the chat,
 * where a file change's diff is (its request does not carry it).
 */
internal fun codexApprovalItems(
    context: android.content.Context,
    pending: List<CodexPending>,
    messages: List<ChatMessage>,
    onReply: (CodexPending, JsonObject, String?) -> Unit,
): List<ApprovalItem> =
    pending.filterNot { it.isQuestion || it.isElicitation }.map { p ->
        val prm = p.params
        val tool = p.itemId?.let { id ->
            messages.asReversed().firstNotNullOfOrNull { m -> m.toolCalls.firstOrNull { it.id == id } }
        }
        val reason = prm.str("reason")
        fun reply(result: JsonObject?, note: String? = null) { result?.let { onReply(p, it, note) } }
        val deny: (String?) -> Unit = { reply(codexApprovalReply(p, allow = false), it) }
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
                        scalar == "decline" -> context.getString(R.string.agclio_chat_codex_approval_decline_continue)
                        scalar == "cancel" -> context.getString(R.string.agclio_chat_codex_approval_decline_stop)
                        execRule != null -> context.getString(R.string.codex_chat_ui_always_allow_rule,
                            execRule.joinToString(" ") { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() })
                        networkRule?.str("action") == "allow" -> context.getString(R.string.agclio_chat_codex_approval_network_allow, networkRule.str("host").orEmpty())
                        networkRule?.str("action") == "deny" -> context.getString(R.string.agclio_chat_codex_approval_network_deny, networkRule.str("host").orEmpty())
                        else -> scalar ?: decision.toString()
                    }
                    val kind = when {
                        scalar == "accept" -> DsButtonKind.PRIMARY
                        scalar == "decline" || scalar == "cancel" || networkRule?.str("action") == "deny" -> DsButtonKind.DANGER
                        else -> DsButtonKind.SECONDARY
                    }
                    ApprovalChoice(label) { reply(codexApprovalDecision(p, decision)) } to kind
                }
                // Prefer the two ordinary native decisions. Never substitute cancel-turn
                // for decline, or create a session approval the native command did not offer.
                val standard = p.commandDecisions == null ||
                    p.commandDecisions?.let { JsonPrimitive("accept") in it && JsonPrimitive("decline") in it } == true
                val nativeSession = when {
                    p.commandDecisions == null -> codexApprovalReply(p, allow = true, forSession = true)
                    else -> codexApprovalDecision(p, JsonPrimitive("acceptForSession"))
                }
                val remaining = nativeActions?.filterIndexed { index, _ ->
                    (p.commandDecisions?.get(index) as? JsonPrimitive)?.contentOrNull !in
                        setOf("accept", "decline", "acceptForSession")
                }?.map { it.first }.orEmpty()
                ApprovalItem(
                    key = p.key,
                    agent = AgentKind.CODEX,
                    icon = if (network != null) DsRoundedIcons.Globe else DsRoundedIcons.Terminal,
                    title = if (network != null) context.getString(R.string.codex_chat_ui_allow_network_access) else context.getString(R.string.codex_chat_ui_run_command),
                    subtitle = network?.let { "${it.str("protocol").orEmpty()} ${it.str("host").orEmpty()}".trim() } ?: prm.str("cwd"),
                    preview = command.takeIf { it.isNotBlank() }?.let { "$ $it" },
                    reason = reason,
                    primary = if (standard) ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { reply(codexApprovalReply(p, allow = true)) }
                        else nativeActions?.firstOrNull()?.first ?: ApprovalChoice(context.getString(R.string.accounts_ui_cancel)) { reply(codexApprovalReply(p, allow = false)) },
                    nativeActions = nativeActions.takeUnless { standard },
                    directDecision = standard,
                    cancelFeedback = standard,
                    sessionChoice = nativeSession?.takeIf { standard }?.let { response ->
                        ApprovalChoice(context.getString(R.string.agclio_chat_permission_session),
                            context.getString(R.string.codex_chat_ui_asks_again_after_restart)) { reply(response) }
                    },
                    always = if (!standard) emptyList() else if (nativeActions != null) remaining else buildList {
                        if (rule.isNotEmpty()) add(ApprovalChoice(context.getString(R.string.codex_chat_ui_always_allow_rule, rule.joinToString(" ")), context.getString(R.string.codex_chat_ui_saves_this_rule)) { reply(codexApprovalRuleReply(p)) })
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
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { reply(codexApprovalReply(p, allow = true)) },
                directDecision = true,
                cancelFeedback = true,
                sessionChoice = ApprovalChoice(context.getString(R.string.agclio_chat_permission_session),
                    context.getString(R.string.codex_chat_ui_asks_again_after_restart)) { reply(codexApprovalReply(p, allow = true, forSession = true)) },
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
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_for_turn)) { reply(codexApprovalReply(p, allow = true)) },
                directDecision = true,
                sessionChoice = ApprovalChoice(context.getString(R.string.agclio_chat_permission_session)) { reply(codexApprovalReply(p, allow = true, forSession = true)) },
                onDeny = deny
            )
            else -> ApprovalItem(
                key = p.key,
                agent = AgentKind.CODEX,
                icon = DsRoundedIcons.Security,
                title = context.getString(R.string.codex_chat_ui_allow_this),
                subtitle = p.method,
                reason = reason,
                primary = ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { reply(codexApprovalReply(p, allow = true)) },
                onDeny = deny
            )
        }
    }

fun codexQuotaWindows(limits: com.agclio.data.agent.codex.CodexRateLimits?, resources: Resources): List<com.agclio.domain.model.QuotaWindowUi> =
    listOfNotNull(limits?.primary, limits?.secondary).map { w ->
        val label = w.windowMinutes?.let { m ->
            when {
                m >= 60 * 24 -> (m / (60 * 24)).let { count -> resources.getQuantityString(R.plurals.agclio_native_chat_quota_days, count.toInt(), count) }
                m >= 60 -> (m / 60).let { count -> resources.getQuantityString(R.plurals.agclio_native_chat_quota_hours, count.toInt(), count) }
                else -> (m).let { count -> resources.getQuantityString(R.plurals.agclio_native_chat_quota_minutes, count.toInt(), count) }
            }
        } ?: resources.getString(R.string.agclio_native_chat_quota_default)
        com.agclio.domain.model.QuotaWindowUi(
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
fun CodexModelSheet(backend: CodexSessionFacade, tools: ModelChoiceTools, onDismiss: () -> Unit) {
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val selected by backend.selectedModelId.collectAsStateWithLifecycle()
    val refreshing by backend.isRefreshingModels.collectAsStateWithLifecycle()
    val error by backend.modelsError.collectAsStateWithLifecycle()
    val limits by backend.chatRateLimits.collectAsStateWithLifecycle()
    val conversation by backend.currentConversation.collectAsStateWithLifecycle()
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
    val resources = LocalResources.current
    val locales = LocalConfiguration.current.locales
    val windows = remember(limits, locales) { codexQuotaWindows(limits, resources) }

    ModelChoiceSheet(tools, onDismiss, refreshing, modelCount = models.size, onRefresh = {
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
                val title = model.displayName.ifBlank { model.id }
                val description = buildList {
                    if (model.isDefault) add(stringResource(R.string.codex_chat_ui_default_suffix).trimStart(' ', '·'))
                    model.description.trim().takeIf { it.isNotBlank() && !it.equals(title, ignoreCase = true) }?.let { add(it) }
                    model.id.takeIf { it.isNotBlank() && !it.equals(title, ignoreCase = true) }?.let { add(it) }
                }.joinToString(" · ")
                ModelChoiceRow(
                    title, description, index, shown.size, model.id == selected,
                    onSelect = {
                        choose {
                            if (backend.currentConversation.value?.id == conversationId &&
                                backend.availableModels.value.any { it.id == model.id }) backend.selectModel(model.id)
                        }
                    },
                    leading = { com.agclio.ui.components.ProviderBrandLogo(providerId = "openai", size = 22.dp) }
                )
            }
        } else if (error == null) {
            item("empty") {
                ModelChoiceMessage(if (query.isNotEmpty()) noMatches else stringResource(R.string.main_ui_no_models_loaded))
            }
        }
    }
}
