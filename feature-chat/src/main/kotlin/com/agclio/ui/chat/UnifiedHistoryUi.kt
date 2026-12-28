package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.data.history.UnifiedConversationStore
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.protocol.dsh.DshSessionRefCandidate
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsObjectRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetFooterNote
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

internal fun unifiedEngineDisplayName(raw: String): String {
    val key = raw.trim().lowercase()
    return when {
        key == "agy" -> "Antigravity"
        key == "claude" -> "Claude Code"
        key == "codex" -> "Codex"
        key == "opencode" -> "OpenCode"
        key == "dsh" -> "DeepSeek"
        key.startsWith("acp:") -> "ACP · ${raw.substringAfter(':').ifBlank { "Agent" }}"
        key.isBlank() -> "Agclio"
        else -> raw
    }
}

internal fun agentKindDisplayName(agent: AgentKind): String =
    unifiedEngineDisplayName(agent.name)

/**
 * Compact removable chip strip displayed above the chat composer when one or more cross-engine
 * handoffs (`mode = "continue"`) or `@thread` references (`mode = "reference"`) are staged for
 * the next outgoing prompt.
 */
@Composable
internal fun PendingThreadContextStrip(
    contexts: List<ChatViewModel.PendingThreadContext>,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (contexts.isEmpty()) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.xs,
            ),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        contexts.forEach { ctx ->
            val isContinue = ctx.mode == "continue"
            val tag = if (isContinue) stringResource(R.string.thread_history_handoff) else stringResource(R.string.thread_history_reference)
            val engineLabel = unifiedEngineDisplayName(ctx.sourceAgent)
            val containerColor = if (isContinue) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            }
            val contentColor = if (isContinue) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            }
            ComposerCompactChip(
                containerColor = containerColor,
                contentColor = contentColor,
                contentPadding = PaddingValues(
                    start = AgclioDesign.spacing.md,
                    end = AgclioDesign.spacing.sm,
                    top = AgclioDesign.spacing.xs,
                    bottom = AgclioDesign.spacing.xs,
                ),
            ) {
                Icon(
                    imageVector = if (isContinue) DsRoundedIcons.History else DsRoundedIcons.Link,
                    contentDescription = null,
                    modifier = Modifier.size(AgclioDesign.iconSizes.xs),
                    tint = contentColor,
                )
                Text(
                    text = "$tag · ${ctx.title.ifBlank { stringResource(R.string.thread_history_fallback) }} ($engineLabel)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = contentColor,
                    modifier = Modifier.widthIn(max = 160.dp),
                )
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = { onRemove(ctx.threadId) }),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.thread_history_remove),
                        modifier = Modifier.size(AgclioDesign.iconSizes.xs),
                        tint = contentColor.copy(alpha = AgclioDesign.alpha.secondaryText),
                    )
                }
            }
        }
    }
}

/**
 * Universal conversation reference picker (`@引用历史对话`) available in every engine.
 *
 * - Uses the same Rust history and session candidates as the composer.
 * - When currently in a DSH session, also queries DSH's native `sessionReferenceResolver/candidates`
 *   in parallel so native DSH `@session` mentions remain available alongside cross-engine threads.
 */
@Composable
internal fun UnifiedThreadReferenceDialog(
    onSearchDshCandidates: (suspend (String) -> List<DshSessionRefCandidate>)?,
    currentConversation: Conversation?,
    onSelectDshNativeMention: (String) -> Unit,
    onAttachUnifiedThread: (UnifiedConversationStore.UnifiedThreadSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var dshCandidates by remember { mutableStateOf<List<DshSessionRefCandidate>>(emptyList()) }
    var unifiedThreads by remember { mutableStateOf<List<UnifiedConversationStore.UnifiedThreadSummary>>(emptyList()) }

    LaunchedEffect(query, onSearchDshCandidates != null, currentConversation?.id, currentConversation?.agent, currentConversation?.acpProvider) {
        if (query.isNotEmpty()) delay(200)
        loading = true
        val trimmed = query.trim()
        coroutineScope {
            val dshJob = async {
                onSearchDshCandidates?.invoke(trimmed).orEmpty()
            }
            val unifiedJob = async {
                UnifiedConversationStore.references(trimmed, limit = 40, current = currentConversation)
                    .getOrElse { emptyList() }
            }
            dshCandidates = dshJob.await()
            unifiedThreads = unifiedJob.await()
        }
        loading = false
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCanvasColor(),
        title = stringResource(R.string.thread_history_reference_title),
    ) {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.thread_history_search_reference),
            clearDescription = stringResource(R.string.thread_history_cancel),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.sm),
        )
        DsSheetScrollColumn(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.76f),
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.lg,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (loading && dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
                DsLoadingRow(label = stringResource(R.string.thread_history_loading_reference))
            } else if (dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Search,
                    title = stringResource(R.string.thread_history_empty_reference),
                    kind = DsEmptyStateKind.INLINE,
                )
            } else {
                if (dshCandidates.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                        DsSectionHeader(title = stringResource(R.string.thread_history_dsh_section))
                        DsGroupedCard {
                            dshCandidates.forEachIndexed { index, item ->
                                if (index > 0) DsInsetDivider()
                                DsObjectRow(
                                    title = item.title,
                                    subtitle = item.mention +
                                        if (!item.sameWorkspace && !item.cwd.isNullOrBlank()) " · ${item.cwd}" else "",
                                    subtitleMaxLines = 1,
                                    onClick = { onSelectDshNativeMention(item.mention) },
                                )
                            }
                        }
                    }
                }
                if (unifiedThreads.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                        DsSectionHeader(title = stringResource(R.string.thread_history_saved_section))
                        DsGroupedCard {
                            unifiedThreads.forEachIndexed { index, thread ->
                                if (index > 0) DsInsetDivider()
                                DsObjectRow(
                                    title = thread.title.ifBlank { stringResource(R.string.thread_history_untitled) },
                                    subtitle = cleanThreadPreview(thread.preview).ifBlank { null },
                                    subtitleMaxLines = 1,
                                    onClick = { onAttachUnifiedThread(thread) },
                                    trailing = {
                                        Text(
                                            text = stringResource(
                                                R.string.thread_history_message_count,
                                                unifiedEngineDisplayName(thread.primaryAgent),
                                                thread.messageCount,
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Target-engine selector for one-tap cross-engine handoff ("切换引擎继续") or same-engine
 * summary restart (stringResource(R.string.thread_history_restart)).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CrossEngineHandoffDialog(
    sourceTitle: String,
    sourceAgentKey: String,
    enabledAgents: Set<AgentKind>,
    enabledAcpProviders: List<AcpProvider>,
    busy: Boolean,
    onSelectTarget: (AgentKind, AcpProvider?) -> Unit,
    onDismiss: () -> Unit,
) {
    val orderedAgents = remember(enabledAgents) {
        listOf(AgentKind.AGY, AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.DSH)
            .filter { it in enabledAgents }
    }
    val scheme = MaterialTheme.colorScheme

    DsBottomSheet(
        onDismiss = { if (!busy) onDismiss() },
        title = stringResource(R.string.thread_history_handoff_title),
        dismissible = !busy,
        skipPartiallyExpanded = true,
    ) {
        DsSheetScrollColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
        ) {
            orderedAgents.forEachIndexed { idx, agent ->
                if (idx > 0) DsSheetDivider()
                val isSame = sourceAgentKey.equals(agent.name, ignoreCase = true)
                DsSheetActionRow(
                    title = agentKindDisplayName(agent),
                    trailingLabel = stringResource(if (isSame) R.string.thread_history_restart else R.string.thread_history_continue),
                    trailingLabelMuted = isSame,
                    enabled = !busy,
                    leading = {
                        AgentBrandLogo(
                            agent = agent,
                            size = 18.dp,
                            tone = BrandLogoTone.BrandColor,
                            tint = scheme.onSurface,
                        )
                    },
                    onClick = { onSelectTarget(agent, null) },
                )
            }
            if (enabledAcpProviders.isNotEmpty()) {
                if (orderedAgents.isNotEmpty()) DsSheetDivider()
                enabledAcpProviders.forEachIndexed { idx, provider ->
                    if (idx > 0) DsSheetDivider()
                    val isSame = sourceAgentKey.equals("acp:${provider.id}", ignoreCase = true)
                    DsSheetActionRow(
                        title = "ACP · ${provider.name.ifBlank { provider.id }}",
                        trailingLabel = stringResource(if (isSame) R.string.thread_history_restart else R.string.thread_history_continue),
                        trailingLabelMuted = isSame,
                        enabled = !busy,
                        leading = {
                            AcpAgentIcon(
                                registryId = provider.registryId,
                                name = provider.name.ifBlank { provider.id },
                                iconUrl = provider.iconUrl,
                                containerSize = 18.dp,
                                iconSize = 18.dp,
                                showContainer = false,
                            )
                        },
                        onClick = { onSelectTarget(AgentKind.AGY, provider) },
                    )
                }
            }
            DsSheetFooterNote(
                text = stringResource(
                    R.string.thread_history_handoff_description,
                    sourceTitle.ifBlank { stringResource(R.string.thread_history_current) },
                ),
            )
        }
    }
}

/** Review the exact bounded Rust context and destination before creating a draft. */
@Composable
internal fun CrossEngineHandoffReview(
    preview: CrossEngineHandoffPreview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val destination = preview.targetAcpProvider?.let { "ACP · ${it.name.ifBlank { it.id }}" }
        ?: agentKindDisplayName(preview.targetAgent)
    ThreadContentDialog(title = stringResource(R.string.thread_handoff_review_title), onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            Text(stringResource(R.string.thread_handoff_review_route,
                preview.context.title.ifBlank { preview.sourceTitle },
                preview.context.sourceAgent.ifBlank { preview.sourceAgent }, destination))
            Text(stringResource(R.string.thread_handoff_review_explanation), style = MaterialTheme.typography.bodySmall)
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(preview.context.context, style = MaterialTheme.typography.bodySmall)
            }
            DsButton(text = stringResource(R.string.thread_handoff_review_confirm), onClick = onConfirm, modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * Offline cross-environment unified history browser allowing users to search, preview normalized
 * transcripts without launching any CLI, attach any thread as `@thread` reference, or hand off to
 * another engine with one tap.
 */
@Composable
internal fun UnifiedHistoryBrowserDialog(
    onAttachReference: (UnifiedConversationStore.UnifiedThreadSummary) -> Unit,
    onRequestHandoff: (UnifiedConversationStore.UnifiedThreadSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var threads by remember { mutableStateOf<List<UnifiedConversationStore.UnifiedThreadSummary>>(emptyList()) }
    var selectedSummary by remember { mutableStateOf<UnifiedConversationStore.UnifiedThreadSummary?>(null) }
    var resolvedDetail by remember { mutableStateOf<Pair<String, UnifiedConversationStore.UnifiedThread?>?>(null) }

    LaunchedEffect(query) {
        if (query.isNotEmpty()) delay(200)
        loading = true
        threads = UnifiedConversationStore.list(query = query.trim(), limit = 80).getOrElse { emptyList() }
        loading = false
    }

    LaunchedEffect(selectedSummary?.id) {
        val id = selectedSummary?.id ?: return@LaunchedEffect
        val detail = UnifiedConversationStore.get(id).getOrNull()?.takeIf { it.id == id }
        if (selectedSummary?.id == id) resolvedDetail = id to detail
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCanvasColor(),
    ) {
        BackHandler(enabled = selectedSummary != null) { selectedSummary = null }
        val activeHeaderSummary = selectedSummary
        if (activeHeaderSummary == null) {
            DsSheetHeader(
                title = stringResource(R.string.thread_history_title),
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                    bottom = AgclioDesign.spacing.sm,
                ),
            )
        } else {
            DsSheetHeader(
                title = activeHeaderSummary.title.ifBlank { stringResource(R.string.thread_history_detail) },
                subtitle = stringResource(
                    R.string.thread_history_message_count,
                    unifiedEngineDisplayName(activeHeaderSummary.primaryAgent),
                    activeHeaderSummary.messageCount,
                ),
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                    bottom = AgclioDesign.spacing.sm,
                ),
                leading = {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Back,
                        contentDescription = stringResource(R.string.thread_history_back),
                        onClick = { selectedSummary = null },
                    )
                },
            )
        }

        DsMorphingContent(
            targetState = selectedSummary,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to == null) -1 else 1 },
            label = "unified_history_browser",
        ) { activeSummary ->
            if (activeSummary == null) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = stringResource(R.string.thread_history_search),
                        clearDescription = stringResource(R.string.accounts_ui_close),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                            .padding(bottom = AgclioDesign.spacing.sm),
                    )
                    DsSheetScrollColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .dsSheetHeightCap(0.72f),
                        contentPadding = PaddingValues(
                            start = AgclioDesign.spacing.screenHorizontal,
                            end = AgclioDesign.spacing.screenHorizontal,
                            bottom = AgclioDesign.spacing.lg,
                        ),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        if (loading && threads.isEmpty()) {
                            DsLoadingRow(label = stringResource(R.string.thread_history_loading))
                        } else if (threads.isEmpty()) {
                            DsEmptyState(
                                icon = DsRoundedIcons.History,
                                title = stringResource(R.string.thread_history_empty),
                                kind = DsEmptyStateKind.INLINE,
                            )
                        } else {
                            DsGroupedCard {
                                threads.forEachIndexed { index, thread ->
                                    if (index > 0) DsInsetDivider()
                                    DsObjectRow(
                                        title = thread.title.ifBlank { stringResource(R.string.thread_history_untitled) },
                                        subtitle = cleanThreadPreview(thread.preview).ifBlank { null },
                                        subtitleMaxLines = 1,
                                        onClick = {
                                            if (selectedSummary?.id != thread.id && resolvedDetail?.first == thread.id) {
                                                resolvedDetail = null
                                            }
                                            selectedSummary = thread
                                        },
                                        trailing = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                            ) {
                                                Text(
                                                    text = stringResource(
                                                        R.string.thread_history_message_count,
                                                        unifiedEngineDisplayName(thread.primaryAgent),
                                                        thread.messageCount,
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                )
                                                Icon(
                                                    imageVector = DsRoundedIcons.Right,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                            DsSectionFooter(text = stringResource(R.string.thread_history_browser_scope))
                        }
                    }
                }
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSheetScrollColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .dsSheetHeightCap(0.62f),
                        contentPadding = PaddingValues(
                            start = AgclioDesign.spacing.screenHorizontal,
                            end = AgclioDesign.spacing.screenHorizontal,
                            top = AgclioDesign.spacing.xs,
                            bottom = AgclioDesign.spacing.md,
                        ),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        val detail = resolvedDetail?.takeIf { it.first == activeSummary.id }
                        if (detail == null) {
                            DsLoadingRow(label = stringResource(R.string.thread_history_loading_detail))
                        } else {
                            val msgs = detail.second?.messages.orEmpty()
                            if (msgs.isEmpty()) {
                                DsEmptyState(
                                    icon = DsRoundedIcons.History,
                                    title = stringResource(R.string.thread_history_empty_detail),
                                    kind = DsEmptyStateKind.INLINE,
                                )
                            } else {
                                msgs.takeLast(40).forEach { msg ->
                                    val isUser = msg.role == "user"
                                    DsCard(
                                        flat = true,
                                        containerColor = if (isUser) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainer
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                                            Text(
                                                text = if (isUser) {
                                                    stringResource(R.string.thread_history_you)
                                                } else {
                                                    unifiedEngineDisplayName(msg.agent.ifBlank { activeSummary.primaryAgent })
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = msg.content,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 4,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = AgclioDesign.spacing.screenHorizontal,
                                end = AgclioDesign.spacing.screenHorizontal,
                                top = AgclioDesign.spacing.sm,
                                bottom = AgclioDesign.spacing.lg,
                            ),
                    ) {
                        DsActionPair(
                            secondaryLabel = stringResource(R.string.thread_history_attach),
                            primaryLabel = stringResource(R.string.thread_history_choose_agent),
                            onSecondary = { onAttachReference(activeSummary) },
                            onPrimary = { onRequestHandoff(activeSummary) },
                        )
                    }
                }
            }
        }
    }
}


private val HTML_COMMENT_REGEX = Regex("<!--[\\s\\S]*?-->")
private val MULTI_WHITESPACE_REGEX = Regex("\\s+")

/** Drops hidden control markers (`<!-- tool_call:… -->`) and collapses whitespace for row previews. */
internal fun cleanThreadPreview(raw: String): String =
    raw.replace(HTML_COMMENT_REGEX, " ")
        .replace(MULTI_WHITESPACE_REGEX, " ")
        .trim()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThreadContentDialog(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        title = title,
        skipPartiallyExpanded = true,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.lg),
        ) {
            content()
        }
    }
}
