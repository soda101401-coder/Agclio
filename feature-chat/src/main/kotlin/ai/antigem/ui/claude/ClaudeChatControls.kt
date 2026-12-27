package ai.antigem.ui.claude

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import ai.antigem.ui.models.ModelChoiceTools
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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.claude.contextLabel
import ai.antigem.data.agent.claude.thinkingLabel
import ai.antigem.data.agent.claude.ClaudeQuotaGroups
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.QuotaAgent
import kotlinx.coroutines.delay

/** Model picker for Claude chats: CLI models, provider models and plan quota groups. */
@Composable
fun ClaudeModelSheet(
    tools: ModelChoiceTools,
    backend: ClaudeSessionFacade,
    account: ClaudeAccountManager,
    onDismiss: () -> Unit
) {
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val selected by backend.selectedModelId.collectAsStateWithLifecycle()
    val refreshingModels by backend.isRefreshingModels.collectAsStateWithLifecycle()
    val refreshingUsage by account.isRefreshingUsage.collectAsStateWithLifecycle()
    val modelsError by backend.modelsError.collectAsStateWithLifecycle()
    val conversation by backend.currentConversation.collectAsStateWithLifecycle()
    val defaultUsage by account.usage.collectAsStateWithLifecycle()
    val nativeAccount by account.sessionAccount.collectAsStateWithLifecycle()
    val providers by backend.providers.collectAsStateWithLifecycle()
    val defaultAccountState by account.state.collectAsStateWithLifecycle()
    val quotaScope by account.quotaScope.collectAsStateWithLifecycle()
    val quotaExt by backend.rustBackend.nativeExt.collectAsStateWithLifecycle()
    val id = conversation?.id
    val scoped = id?.let(backend::requiresNativeAccount) == true
    val runtime = id?.let(backend::nativeRuntimeId)
    val owner = remember(id, quotaScope, quotaExt) { id?.let(backend::quotaSessionOwner) }
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val scopedAccount = account.observedSessionAccount(nativeAccount, id, runtime, owner)
    val usage = if (scoped) scopedAccount?.usage else account.observedDefaultUsage(defaultUsage)
    val accountState = if (scoped) scopedAccount?.state else defaultAccountState
    fun refreshQuota(force: Boolean) {
        if (!scoped) account.refreshUsage(force = force, recheckSignIn = force)
        else if (id != null && (runtime != null || remote)) account.refreshSessionAccount(id, runtime, force) { backend.quotaSessionOwner(id) }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    val groupOverrides by ModelGroupPrefs.overrides(QuotaAgent.CLAUDE).collectAsStateWithLifecycle()
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.CLAUDE).collectAsStateWithLifecycle()
    var editingGroups by remember { mutableStateOf(false) }
    // plan limits as groups: "All models" (5h + 7d) and one per model with its own weekly share (Fable)
    val quotaGroups = remember(usage) { ClaudeQuotaGroups.groupsForUsage(usage) }

    LaunchedEffect(id, runtime, owner, quotaScope) {
        // Reuse a recent account observation; a scoped row follows its own native account.
        val stale = !scoped && System.currentTimeMillis() - account.usageUpdatedAt.value > 5 * 60_000L
        refreshQuota(force = stale)
        backend.refreshInfo(force = backend.availableModels.value.isEmpty() || backend.modelsError.value != null)
        backend.refreshProviders()
    }

    val signedOut = accountState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT
    val rows = remember(signedOut, models) {
        if (signedOut) emptyList() else models.filter { ClaudeSessionFacade.providerOf(it.id).isEmpty() }
            .map { Triple(it.id, it.displayName, it.description) }
    }
    val customSections = remember(providers) { providers.filter { it.models.isNotEmpty() } }
    val planGroups = quotaGroups.takeIf { rows.isNotEmpty() }.orEmpty()
    val byGroup = remember(rows, planGroups, groupOverrides) {
        rows.groupBy { (value, name, _) -> ClaudeQuotaGroups.groupOf(value, name, planGroups, groupOverrides)?.id }
    }
    val modelGroup = stringResource(R.string.codex_chat_ui_all_models)
    ModelChoiceSheet(
        tools = tools,
        onDismiss = onDismiss,
        refreshing = refreshingModels || refreshingUsage,
        modelCount = rows.size + customSections.sumOf { it.models.size },
        onRefresh = {
            backend.refreshInfo(force = true)
            refreshQuota(force = true)
        },
        actions = {
            if (planGroups.size > 1) EditGroupsAction(editingGroups, AppColors.primary) { editingGroups = !editingGroups }
        }
    ) { query, noMatches, choose ->
        item("edit") {
            DsExpandableContent(expanded = editingGroups) {
                EditGroupsBanner(AppColors.primary) { editingGroups = false }
            }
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
                item("group:$i:${group?.id.orEmpty()}") {
                    ModelChoiceGroupLabel(title, shown.size, firstGroup, group?.headerWindows.orEmpty())
                }
                itemsIndexed(shown, key = { _, model -> "native:${model.first}" }, contentType = { _, _ -> "model" }) { index, (value, name, desc) ->
                    val displayTitle = name.ifBlank { value }
                    val subtitle = buildList {
                        desc.trim().takeIf { it.isNotBlank() && !it.equals(displayTitle, ignoreCase = true) }?.let { add(it) }
                        value.takeIf { it.isNotBlank() && !it.equals(displayTitle, ignoreCase = true) && !desc.contains(it, ignoreCase = true) }?.let { add(it) }
                    }.joinToString(" · ")
                    ModelChoiceRow(
                        displayTitle, subtitle, index, shown.size, value == selected,
                        onSelect = { choose {
                            if (backend.availableModels.value.any { it.id == value }) backend.selectModel(value)
                        } },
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
                    val displayTitle = model.name?.takeIf { it.isNotBlank() } ?: model.id
                    val description = listOfNotNull(
                        ctxLabel ?: "上下文未知",
                        model.thinkingLabel(provider),
                        model.id.takeIf { it.isNotBlank() && !it.equals(displayTitle, ignoreCase = true) }
                    ).joinToString(" · ")
                    ModelChoiceRow(
                        displayTitle,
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

/** Plan limits and this chat's cost (the `/usage` command). */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ClaudeUsageDialog(account: ClaudeAccountManager, backend: ClaudeSessionFacade, onDismiss: () -> Unit) {
    val conversation by backend.currentConversation.collectAsStateWithLifecycle()
    val defaultUsage by account.usage.collectAsStateWithLifecycle()
    val defaultStatus by account.status.collectAsStateWithLifecycle()
    val sessionAccount by account.sessionAccount.collectAsStateWithLifecycle()
    val quotaScope by account.quotaScope.collectAsStateWithLifecycle()
    val quotaExt by backend.rustBackend.nativeExt.collectAsStateWithLifecycle()
    val id = conversation?.id
    val scoped = id?.let(backend::requiresNativeAccount) == true
    val runtime = id?.let(backend::nativeRuntimeId)
    val owner = remember(id, quotaScope, quotaExt) { id?.let(backend::quotaSessionOwner) }
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val native = account.observedSessionAccount(sessionAccount, id, runtime, owner)
    val usage = if (scoped) native?.usage else account.observedDefaultUsage(defaultUsage)
    val status = if (scoped) native?.status else defaultStatus
    val refresh = {
        if (!scoped) account.refreshUsage(force = true)
        else if (id != null && (runtime != null || remote)) account.refreshSessionAccount(id, runtime, force = true) { backend.quotaSessionOwner(id) }
        else account.clearSessionAccount()
    }
    val quotaGroups = remember(usage) { ClaudeQuotaGroups.groupsForUsage(usage) }
    val sessionUsage by backend.rustBackend.sessionUsage.collectAsStateWithLifecycle()
    val cost = sessionUsage.takeIf { id != null && it.conversationId == id && it.costCurrency.equals("USD", ignoreCase = true) }
        ?.totalCostUsd
    val selected by backend.selectedModelId.collectAsStateWithLifecycle()
    // Usage and cost are shown only for Claude's own models.
    val customProvider = ClaudeSessionFacade.providerOf(selected).isNotEmpty()
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(id, runtime, owner, quotaScope, customProvider) {
        if (!customProvider) {
            loading = true
            refresh()
            delay(1_500)
            loading = false
        }
    }
    val plan = (usage?.subscription_type ?: status?.auth?.subscriptionType)?.let { ai.antigem.ui.agents.claudePlanLabel(it) }
    DsBottomSheet(onDismiss = onDismiss) {
        DsSheetHeader(
            title = stringResource(R.string.claude_chat_controls_usage),
            subtitle = if (customProvider) null else listOfNotNull(
                "Claude Code",
                plan?.let { stringResource(R.string.claude_chat_controls_plan_suffix, it) },
            ).joinToString(" · "),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.lg,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (customProvider) {
                DsSectionFooter(
                    text = stringResource(R.string.claude_chat_controls_custom_provider_usage_note, backend.modelLabel(selected)),
                )
            } else {
                val allModels = quotaGroups.firstOrNull { it.id == ClaudeQuotaGroups.ALL }
                when {
                    quotaGroups.isNotEmpty() -> {
                        allModels?.fiveHour?.let {
                            UsageBar(stringResource(R.string.claude_chat_controls_current_session_five_hour), 1.0 - it.remaining, formatReset(it.resetIso))
                        }
                        allModels?.weekly?.firstOrNull()?.let {
                            UsageBar(stringResource(R.string.claude_chat_controls_this_week_all_models), 1.0 - it.remaining, formatReset(it.resetIso))
                        }
                        quotaGroups.filter { it.id != ClaudeQuotaGroups.ALL }.forEach { group ->
                            group.weekly.firstOrNull()?.let {
                                UsageBar(stringResource(R.string.claude_chat_controls_this_week_scoped, group.title), 1.0 - it.remaining, formatReset(it.resetIso))
                            }
                        }
                    }
                    loading -> DsLoadingRow(stringResource(R.string.claude_chat_controls_loading_plan_usage))
                    usage?.rate_limits_available == false ->
                        DsSectionFooter(text = stringResource(R.string.claude_chat_controls_plan_limits_do_not_apply_to_this))
                    else -> DsSectionFooter(text = stringResource(R.string.claude_chat_controls_plan_usage_is_not_available_right_now))
                }
                DsHairlineDivider()
                DsMetricBar(
                    label = stringResource(R.string.claude_chat_controls_this_chat),
                    value = if (cost != null && cost > 0) String.format(java.util.Locale.US, "$%.2f", cost) else "–",
                    fraction = null,
                )
                DsSectionFooter(text = stringResource(R.string.claude_chat_controls_cost_is_what_this_chat_would_cost))
            }
        }
    }
}

@Composable
fun ReadOnlySubagentNote(agentType: String?, modifier: Modifier = Modifier) {
    val typeName = agentType?.takeIf { it.isNotBlank() }
    Surface(
        modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(DsRoundedIcons.Branch, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (typeName == null) {
                    stringResource(R.string.claude_chat_controls_read_only_subagent)
                } else {
                    stringResource(R.string.claude_chat_controls_read_only_subagent_named, typeName)
                },
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )
        }
    }
}

