package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.codex.CodexPending
import ai.antigem.data.agent.codex.codexApprovalDecision
import ai.antigem.data.agent.codex.codexApprovalReply
import ai.antigem.data.agent.codex.codexApprovalRuleReply
import ai.antigem.data.agent.codex.CodexTranscript
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsStatusContentColor
import ai.antigem.ui.models.ModelChoiceGroupLabel
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.modelMatches
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import android.content.res.Resources
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
                ApprovalItem(
                    key = p.key,
                    agent = AgentKind.CODEX,
                    icon = if (network != null) DsRoundedIcons.Globe else DsRoundedIcons.Terminal,
                    title = if (network != null) context.getString(R.string.codex_chat_ui_allow_network_access) else context.getString(R.string.codex_chat_ui_run_command),
                    subtitle = network?.let { "${it.str("protocol").orEmpty()} ${it.str("host").orEmpty()}".trim() } ?: prm.str("cwd"),
                    preview = command.takeIf { it.isNotBlank() }?.let { "$ $it" },
                    reason = reason,
                    primary = nativeActions?.firstOrNull()?.first ?: ApprovalChoice(context.getString(R.string.codex_chat_ui_allow)) { reply(codexApprovalReply(p, allow = true)) },
                    nativeActions = nativeActions,
                    always = if (nativeActions != null) emptyList() else buildList {
                        add(ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_for_session), context.getString(R.string.codex_chat_ui_asks_again_after_restart)) { reply(codexApprovalReply(p, allow = true, forSession = true)) })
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
                always = listOf(ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_edits_for_session), context.getString(R.string.codex_chat_ui_asks_again_after_restart)) { reply(codexApprovalReply(p, allow = true, forSession = true)) }),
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
                always = listOf(ApprovalChoice(context.getString(R.string.codex_chat_ui_allow_for_session)) { reply(codexApprovalReply(p, allow = true, forSession = true)) }),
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

fun codexQuotaWindows(limits: ai.antigem.data.agent.codex.CodexRateLimits?, resources: Resources): List<ai.antigem.domain.model.QuotaWindowUi> =
    listOfNotNull(limits?.primary, limits?.secondary).map { w ->
        val label = w.windowMinutes?.let { m ->
            when {
                m >= 60 * 24 -> (m / (60 * 24)).let { count -> resources.getQuantityString(R.plurals.agclio_native_chat_quota_days, count.toInt(), count) }
                m >= 60 -> (m / 60).let { count -> resources.getQuantityString(R.plurals.agclio_native_chat_quota_hours, count.toInt(), count) }
                else -> (m).let { count -> resources.getQuantityString(R.plurals.agclio_native_chat_quota_minutes, count.toInt(), count) }
            }
        } ?: resources.getString(R.string.agclio_native_chat_quota_default)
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
fun CodexModelSheet(backend: CodexSessionFacade, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val selected by backend.selectedModelId.collectAsStateWithLifecycle()
    val refreshing by backend.isRefreshingModels.collectAsStateWithLifecycle()
    val error by backend.modelsError.collectAsStateWithLifecycle()
    val limits by backend.chatRateLimits.collectAsStateWithLifecycle()
    val conversation by backend.currentConversation.collectAsStateWithLifecycle()
    val conversationId = conversation?.id
    val tierControl by remember(backend, conversationId, selected) { backend.observeNextTurnSpeed(selected) }
        .collectAsStateWithLifecycle(initialValue = null)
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

    ModelChoiceSheet(onDismiss, refreshing, modelCount = models.size, onRefresh = {
        backend.refreshModels()
        scope.launch { refreshFocusedLimits() }
    }) { query, noMatches, choose ->
        if (error != null) item("error") { ModelChoiceMessage(error.orEmpty(), error = true) }
        val shown = models.filter { modelMatches(query, "Codex", it.displayName, it.id, it.description) }
        val activeTiers = tierControl?.takeIf { query.isBlank() && conversationId != null && it.choices.isNotEmpty() }
        val totalRows = shown.size + if (activeTiers != null && shown.isNotEmpty()) 1 else 0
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
                    title, description, index, totalRows, model.id == selected,
                    onSelect = {
                        choose {
                            if (backend.currentConversation.value?.id == conversationId &&
                                backend.availableModels.value.any { it.id == model.id }) backend.selectModel(model.id)
                        }
                    },
                    leading = { ai.antigem.ui.components.ProviderBrandLogo(providerId = "openai", size = 22.dp) }
                )
            }
            if (activeTiers != null) {
                item("native-tier-slider") {
                    val binding = backend.controlBinding(conversationId, selected, activeTiers)
                    val options = activeTiers.choices
                    val selectedId = activeTiers.selectedId
                    val prepared = options.firstOrNull { it.id == activeTiers.transition?.targetId }
                    val selectedOption = options.firstOrNull { it.id == selectedId }
                    val visibleOption = prepared ?: selectedOption
                    val isWarning = visibleOption != null && visibleOption.id !in setOf("default", "flex", "inherit")
                    val segmentOptions = options.map { DsSegmentOption<String?>(value = it.id, label = it.label) }
                    val hintText = when {
                        prepared != null -> prepared.label + " · " + stringResource(R.string.composer_applies_on_send)
                        !selectedOption?.description.isNullOrBlank() -> selectedOption?.description.orEmpty()
                        else -> stringResource(R.string.agclio_native_chat_codex_tier_no_override)
                    }
                    val colors = MaterialTheme.colorScheme
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.xs)
                    ) {
                        DsHairlineDivider(
                            modifier = Modifier.padding(
                                horizontal = AgclioDesign.spacing.xs,
                                vertical = AgclioDesign.spacing.xs
                            )
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(AgclioDesign.spacing.xs),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Text(
                                text = stringResource(R.string.agclio_native_chat_codex_service_tier),
                                style = AgclioDesign.typography.sectionTitle.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onSurface,
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xxs)
                            )
                            DsAdaptiveSlidingSelector(
                                options = segmentOptions,
                                selected = selectedId,
                                onSelect = { targetId ->
                                    if (targetId != null && binding != null) {
                                        backend.selectChatOption(AgentControlRequest(binding, activeTiers.id, targetId, activeTiers.semantic))
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                style = DsSlidingSelectorStyle.HighContrast,
                                enabled = !refreshing && binding != null,
                                size = DsSlidingSelectorSize.Compact,
                                textStyle = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium)
                            )
                            Text(
                                text = hintText,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = if (isWarning) dsStatusContentColor(DsStatusTone.WARNING) else colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xxs)
                            )
                        }
                    }
                }
            }
        } else if (error == null) {
            item("empty") {
                ModelChoiceMessage(if (query.isNotEmpty()) noMatches else stringResource(R.string.main_ui_no_models_loaded))
            }
        }
    }
}
