package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.history.UnifiedConversationStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
            val tag = if (isContinue) "接力" else "引用"
            val engineLabel = unifiedEngineDisplayName(ctx.sourceAgent)
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isContinue) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                } else {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                },
                border = BorderStroke(
                    width = 0.5.dp,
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
                        text = "$tag · ${ctx.title.ifBlank { "历史对话" }} ($engineLabel)",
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
                    IconButton(
                        onClick = { onRemove(ctx.threadId) },
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Close,
                            contentDescription = "移除上下文",
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("引用历史对话 (@thread)") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索任意引擎的历史对话标题或内容…",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (loading && dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
                        Text(
                            "正在检索可引用对话…",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (dshCandidates.isEmpty() && unifiedThreads.isEmpty()) {
                        Text(
                            "暂无可引用的历史对话。完成任意一轮对话后会自动镜像到跨引擎历史库。",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        if (dshCandidates.isNotEmpty()) {
                            Text(
                                "DSH 原生引用 (@session)",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            dshCandidates.forEach { item ->
                                Surface(
                                    onClick = { onSelectDshNativeMention(item.mention) },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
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
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            }
                        }
                        if (unifiedThreads.isNotEmpty()) {
                            Text(
                                "全引擎统一历史镜像（离线跨引擎）",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            unifiedThreads.forEach { thread ->
                                Surface(
                                    onClick = { onAttachUnifiedThread(thread) },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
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
                                                thread.title.ifBlank { "未命名对话" },
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                "${unifiedEngineDisplayName(thread.primaryAgent)} · ${thread.messageCount} 条",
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
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/**
 * Target-engine selector for one-tap cross-engine handoff ("切换引擎继续") or same-engine
 * summary restart ("当前引擎 · 摘要新开").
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

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("切换引擎继续对话") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "将「${sourceTitle.ifBlank { "当前对话" }}」的上下文打包接力到新对话，发送下一条消息时自动带入，原 CLI 会话保持完整不受影响。",
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    orderedAgents.forEach { agent ->
                        val isSame = sourceAgentKey.equals(agent.name, ignoreCase = true)
                        Surface(
                            onClick = { if (!busy) onSelectTarget(agent, null) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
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
                                    if (isSame) "当前引擎 · 摘要新开" else "切换继续",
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
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        enabledAcpProviders.forEach { provider ->
                            val isSame = sourceAgentKey.equals("acp:${provider.id}", ignoreCase = true)
                            Surface(
                                onClick = { if (!busy) onSelectTarget(AgentKind.AGY, provider) },
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth(),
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
                                        if (isSame) "当前引擎 · 摘要新开" else "切换继续",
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
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
        },
    )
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                selectedSummary?.title?.ifBlank { "历史对话详情" } ?: "全引擎统一历史镜像",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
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
                            "${unifiedEngineDisplayName(activeSummary.primaryAgent)} · ${activeSummary.messageCount} 条消息",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(onClick = { selectedSummary = null }) {
                            Text("返回列表", fontSize = 12.sp)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            onClick = { onAttachReference(activeSummary) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                "引用到当前对话",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                        Surface(
                            onClick = { onRequestHandoff(activeSummary) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                "选引擎继续",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                    HorizontalDivider()
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (loadingDetail) {
                            Text("正在加载离线记录…", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            val msgs = selectedDetail?.messages.orEmpty()
                            if (msgs.isEmpty()) {
                                Text("暂无可展示的消息内容。", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                msgs.takeLast(40).forEach { msg ->
                                    val isUser = msg.role == "user"
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (isUser) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainer
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Text(
                                                if (isUser) "你" else unifiedEngineDisplayName(msg.agent.ifBlank { activeSummary.primaryAgent }),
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
                        placeholder = "离线搜索所有引擎的历史对话…",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (loading && threads.isEmpty()) {
                            Text("正在读取跨环境镜像…", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (threads.isEmpty()) {
                            Text(
                                "当前还没有镜像记录。任意引擎完成一轮对话后，都会自动保存在跨环境历史库中，切换 Linux/Termux 也能离线查看和接力。",
                                fontSize = 12.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            threads.forEach { thread ->
                                Surface(
                                    onClick = { selectedSummary = thread },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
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
                                                thread.title.ifBlank { "未命名对话" },
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                "${unifiedEngineDisplayName(thread.primaryAgent)} · ${thread.messageCount} 条",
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
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
