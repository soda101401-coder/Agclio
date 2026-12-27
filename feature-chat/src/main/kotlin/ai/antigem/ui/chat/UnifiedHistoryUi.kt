package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.history.UnifiedConversationStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsChoiceSurface
import ai.antigem.ui.designsystem.DsChoiceSurfaceKind
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsObjectRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.dsGroupedCanvasColor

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
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        contexts.forEach { ctx ->
            val isContinue = ctx.mode == "continue"
            val tag = if (isContinue) stringResource(R.string.thread_history_handoff) else stringResource(R.string.thread_history_reference)
            val engineLabel = unifiedEngineDisplayName(ctx.sourceAgent)
            DsTopBarCapsuleSurface(
                color = if (isContinue) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                } else {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                },
                border = BorderStroke(
                    width = AgclioDesign.borders.hairline,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                ),
            ) {
                Row(
                    modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (isContinue) DsRoundedIcons.History else DsRoundedIcons.Link,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (isContinue) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "$tag · ${ctx.title.ifBlank { stringResource(R.string.thread_history_fallback) }} ($engineLabel)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (isContinue) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.widthIn(max = 180.dp).padding(end = 2.dp),
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.thread_history_remove),
                        onClick = { onRemove(ctx.threadId) },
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

    LaunchedEffect(query, onSearchDshCandidates != null, currentConversation?.id, currentConversation?.agent, currentConversation?.acpProvider ) {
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
        DsSheetScrollColumn {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.thread_history_search_reference),
            clearDescription = stringResource(R.string.thread_history_cancel),
            modifier = Modifier.fillMaxWidth(),
        )
        if (loading && dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
            DsLoadingRow(label = stringResource(R.string.thread_history_loading_reference))
        } else if (dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
            Text(
                text = stringResource(R.string.thread_history_empty_reference),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            // DsSheetScrollColumn already hosts a verticalScroll container; nesting weight(1f) + verticalScroll collapses to 0px.
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                if (dshCandidates.isNotEmpty()) {
                    DsSectionHeader(title = stringResource(R.string.thread_history_dsh_section))
                    dshCandidates.forEach { item ->
                        DsObjectRow(
                            title = item.title,
                            subtitle = item.mention +
                                if (!item.sameWorkspace && !item.cwd.isNullOrBlank()) " · ${item.cwd}" else "",
                            onClick = { onSelectDshNativeMention(item.mention) },
                        )
                    }
                }
                if (unifiedThreads.isNotEmpty()) {
                    DsSectionHeader(title = stringResource(R.string.thread_history_saved_section))
                    unifiedThreads.forEach { thread ->
                        DsObjectRow(
                            title = thread.title.ifBlank { stringResource(R.string.thread_history_untitled) },
                            subtitle = cleanThreadPreview(thread.preview).ifBlank { null },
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
                if (idx > 0) DsInsetDivider(startIndent = 56.dp)
                val isSame = sourceAgentKey.equals(agent.name, ignoreCase = true)
                CrossEngineTargetRow(
                    label = agentKindDisplayName(agent),
                    isSame = isSame,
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
                if (orderedAgents.isNotEmpty()) DsInsetDivider(startIndent = 56.dp)
                enabledAcpProviders.forEachIndexed { idx, provider ->
                    if (idx > 0) DsInsetDivider(startIndent = 56.dp)
                    val isSame = sourceAgentKey.equals("acp:${provider.id}", ignoreCase = true)
                    CrossEngineTargetRow(
                        label = "ACP · ${provider.name.ifBlank { provider.id }}",
                        isSame = isSame,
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
            DsSectionFooter(
                text = stringResource(
                    R.string.thread_history_handoff_description,
                    sourceTitle.ifBlank { stringResource(R.string.thread_history_current) },
                ),
                modifier = Modifier
                    .padding(horizontal = AgclioDesign.spacing.xs)
                    .padding(top = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.lg),
            )
        }
    }
}

@Composable
private fun CrossEngineTargetRow(
    label: String,
    isSame: Boolean,
    enabled: Boolean,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val actionLabel = if (isSame) {
        stringResource(R.string.thread_history_restart)
    } else {
        stringResource(R.string.thread_history_continue)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.listRow)
            .alpha(if (enabled) 1f else AgclioDesign.alpha.disabled)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .background(scheme.onSurface.copy(alpha = AgclioDesign.alpha.subtleBg)),
            contentAlignment = Alignment.Center,
        ) {
            leading()
        }
        Text(
            text = label,
            style = AgclioDesign.typography.rowTitle,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = actionLabel,
                fontSize = 12.5.sp,
                fontWeight = if (isSame) FontWeight.Normal else FontWeight.SemiBold,
                color = if (isSame) scheme.onSurfaceVariant else scheme.primary,
                maxLines = 1,
            )
            Icon(
                imageVector = DsRoundedIcons.Forward,
                contentDescription = null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(14.dp),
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

    ThreadContentDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.thread_history_title),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DsSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.thread_history_search),
                clearDescription = stringResource(R.string.accounts_ui_close),
                modifier = Modifier.fillMaxWidth(),
            )
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DsSectionFooter(text = stringResource(R.string.thread_history_browser_scope))
                if (loading && threads.isEmpty()) {
                    Text(stringResource(R.string.thread_history_loading), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (threads.isEmpty()) {
                    Text(
                        stringResource(R.string.thread_history_empty),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    threads.forEach { thread ->
                        DsChoiceSurface(
                            selected = false,
                            kind = DsChoiceSurfaceKind.PICKER,
                            onClick = {
                                if (selectedSummary?.id != thread.id && resolvedDetail?.first == thread.id) {
                                    resolvedDetail = null
                                }
                                selectedSummary = thread
                            },
                            modifier = Modifier.heightIn(min = AgclioDesign.sizes.touchTarget),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        thread.title.ifBlank { stringResource(R.string.thread_history_untitled) },
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        stringResource(R.string.thread_history_message_count, unifiedEngineDisplayName(thread.primaryAgent), thread.messageCount),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                val cleanedPreview = cleanThreadPreview(thread.preview)
                                if (cleanedPreview.isNotBlank()) {
                                    Text(
                                        cleanedPreview,
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    selectedSummary?.let { activeSummary ->
        ThreadContentDialog(
            onDismiss = { selectedSummary = null },
            title = activeSummary.title.ifBlank { stringResource(R.string.thread_history_detail) },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.thread_history_message_count, unifiedEngineDisplayName(activeSummary.primaryAgent), activeSummary.messageCount),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    DsButton(stringResource(R.string.thread_history_back), onClick = { selectedSummary = null }, kind = DsButtonKind.TEXT)
                }
                DsActionPair(
                    secondaryLabel = stringResource(R.string.thread_history_attach),
                    primaryLabel = stringResource(R.string.thread_history_choose_agent),
                    onSecondary = { onAttachReference(activeSummary) },
                    onPrimary = { onRequestHandoff(activeSummary) },
                )
                DsHairlineDivider()
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val detail = resolvedDetail?.takeIf { it.first == activeSummary.id }
                    if (detail == null) {
                        Text(stringResource(R.string.thread_history_loading_detail), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val msgs = detail.second?.messages.orEmpty()
                        if (msgs.isEmpty()) {
                            Text(stringResource(R.string.thread_history_empty_detail), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                            if (isUser) stringResource(R.string.thread_history_you) else unifiedEngineDisplayName(msg.agent.ifBlank { activeSummary.primaryAgent }),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            msg.content,
                                            fontSize = 12.5.sp,
                                            maxLines = 12,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}


/** Drops hidden control markers (`<!-- tool_call:… -->`) and collapses whitespace for row previews. */
internal fun cleanThreadPreview(raw: String): String =
    raw.replace(Regex("<!--[\\s\\S]*?-->"), " ")
        .replace(Regex("\\s+"), " ")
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
