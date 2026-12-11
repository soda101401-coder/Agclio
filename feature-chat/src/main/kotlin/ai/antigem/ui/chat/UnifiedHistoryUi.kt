package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.history.UnifiedConversationStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsChoiceSurface
import ai.antigem.ui.designsystem.DsChoiceSurfaceKind
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal fun unifiedEngineDisplayName(raw: String): String {
    val key = raw.trim().lowercase()
    return when {
        key == "agy" -> "AGY"
        key == "claude" -> "Claude Code"
        key == "codex" -> "Codex"
        key == "opencode" -> "OpenCode"
        key == "dsh" -> "DSH"
        key.startsWith("acp:") -> "ACP · ${raw.substringAfter(':').ifBlank { "Agent" }}"
        key.isBlank() -> "Agclio"
        else -> raw
    }
}

internal fun agentKindDisplayName(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> "AGY"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.CODEX -> "Codex"
    AgentKind.DSH -> "DSH"
}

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
                    width = AntiGemDesign.borders.hairline,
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
                        modifier = Modifier.padding(end = 2.dp),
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
 * - Always queries Agclio's cross-environment unified mirror (`UnifiedConversationStore.list`),
 *   working offline and across AGY / Claude / Codex / OpenCode / DSH / ACP.
 * - When currently in a DSH session, also queries DSH's native `sessionReferenceResolver/candidates`
 *   in parallel so native DSH `@session` mentions remain available alongside cross-engine threads.
 */
@Composable
internal fun UnifiedThreadReferenceDialog(
    dshBackend: DshChatBackend?,
    currentConversationId: String?,
    onSelectDshNativeMention: (String) -> Unit,
    onAttachUnifiedThread: (UnifiedConversationStore.UnifiedThreadSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var dshCandidates by remember { mutableStateOf<List<DshSessionRefCandidate>>(emptyList()) }
    var unifiedThreads by remember { mutableStateOf<List<UnifiedConversationStore.UnifiedThreadSummary>>(emptyList()) }

    LaunchedEffect(query, dshBackend) {
        loading = true
        val trimmed = query.trim()
        coroutineScope {
            val dshJob = async {
                dshBackend?.sessionRefCandidates(trimmed)?.getOrElse { emptyList() }.orEmpty()
            }
            val unifiedJob = async {
                UnifiedConversationStore.list(query = trimmed, limit = 40)
                    .getOrElse { emptyList() }
                    .filterNot { it.id == currentConversationId }
            }
            dshCandidates = dshJob.await()
            unifiedThreads = unifiedJob.await()
        }
        loading = false
    }

    ThreadContentDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.thread_history_reference_title),
        closeLabel = stringResource(R.string.accounts_ui_close),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DsTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.thread_history_search_reference),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (loading && dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
                    Text(
                        stringResource(R.string.thread_history_loading_reference),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
                    Text(
                        stringResource(R.string.thread_history_empty_reference),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    if (dshCandidates.isNotEmpty()) {
                        Text(
                            stringResource(R.string.thread_history_dsh_section),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        dshCandidates.forEach { item ->
                            DsChoiceSurface(
                                selected = false,
                                kind = DsChoiceSurfaceKind.PICKER,
                                onClick = { onSelectDshNativeMention(item.mention) },
                                modifier = Modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                    Text(
                                        item.title,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        item.mention + (if (!item.sameWorkspace && !item.cwd.isNullOrBlank()) " · ${item.cwd}" else ""),
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (unifiedThreads.isNotEmpty()) {
                            DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }
                    if (unifiedThreads.isNotEmpty()) {
                        Text(
                            stringResource(R.string.thread_history_saved_section),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        unifiedThreads.forEach { thread ->
                            DsChoiceSurface(
                                selected = false,
                                kind = DsChoiceSurfaceKind.PICKER,
                                onClick = { onAttachUnifiedThread(thread) },
                                modifier = Modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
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
                                    if (thread.preview.isNotBlank()) {
                                        Text(
                                            thread.preview,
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
    }
}

/**
 * Target-engine selector for one-tap cross-engine handoff ("切换引擎继续") or same-engine
 * summary restart (stringResource(R.string.thread_history_restart)).
 */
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
        val list = listOf(AgentKind.AGY, AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.DSH)
            .filter { it in enabledAgents }
        if (list.isNotEmpty()) list else listOf(AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.DSH)
    }

    ThreadContentDialog(
        onDismiss = { if (!busy) onDismiss() },
        title = stringResource(R.string.thread_history_handoff_title),
        closeLabel = stringResource(R.string.thread_history_cancel),
        closeEnabled = !busy,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.thread_history_handoff_description, sourceTitle.ifBlank { stringResource(R.string.thread_history_current) }),
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                orderedAgents.forEach { agent ->
                    val isSame = sourceAgentKey.equals(agent.name, ignoreCase = true)
                    DsChoiceSurface(
                        selected = false,
                        kind = DsChoiceSurfaceKind.PICKER,
                        onClick = { onSelectTarget(agent, null) },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                agentKindDisplayName(agent),
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                if (isSame) stringResource(R.string.thread_history_restart) else stringResource(R.string.thread_history_continue),
                                fontSize = 11.5.sp,
                                color = if (isSame) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                    }
                }
                if (enabledAcpProviders.isNotEmpty()) {
                    DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                    enabledAcpProviders.forEach { provider ->
                        val isSame = sourceAgentKey.equals("acp:${provider.id}", ignoreCase = true)
                        DsChoiceSurface(
                            selected = false,
                            kind = DsChoiceSurfaceKind.PICKER,
                            onClick = { onSelectTarget(AgentKind.AGY, provider) },
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "ACP · ${provider.name.ifBlank { provider.id }}",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    if (isSame) stringResource(R.string.thread_history_restart) else stringResource(R.string.thread_history_continue),
                                    fontSize = 11.5.sp,
                                    color = if (isSame) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.primary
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
    var selectedDetail by remember { mutableStateOf<UnifiedConversationStore.UnifiedThread?>(null) }
    var loadingDetail by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        loading = true
        threads = UnifiedConversationStore.list(query = query.trim(), limit = 80).getOrElse { emptyList() }
        loading = false
    }

    LaunchedEffect(selectedSummary?.id) {
        val id = selectedSummary?.id ?: run {
            selectedDetail = null
            return@LaunchedEffect
        }
        loadingDetail = true
        selectedDetail = UnifiedConversationStore.get(id).getOrNull()
        loadingDetail = false
    }

    ThreadContentDialog(
        onDismiss = onDismiss,
        title = selectedSummary?.title?.ifBlank { stringResource(R.string.thread_history_detail) } ?: stringResource(R.string.thread_history_title),
        closeLabel = stringResource(R.string.accounts_ui_close),
    ) {
        val activeSummary = selectedSummary
        if (activeSummary != null) {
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
                    if (loadingDetail) {
                        Text(stringResource(R.string.thread_history_loading_detail), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val msgs = selectedDetail?.messages.orEmpty()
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
                                    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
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
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.thread_history_search),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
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
                                onClick = { selectedSummary = thread },
                                modifier = Modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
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
                                    if (thread.preview.isNotBlank()) {
                                        Text(
                                            thread.preview,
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
    }
}


@Composable
private fun ThreadContentDialog(
    title: String,
    closeLabel: String,
    onDismiss: () -> Unit,
    closeEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    DsContentDialog(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.padding(AntiGemDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.weight(1f, fill = false)) { content() }
            DsButton(
                text = closeLabel,
                onClick = onDismiss,
                enabled = closeEnabled,
                kind = DsButtonKind.TEXT,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}
