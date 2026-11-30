package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AgyNativeChildSnapshot
import ai.antigem.data.agent.acp.AcpNativeChildEntry
import ai.antigem.data.agent.acp.AcpNativeChildSession
import ai.antigem.data.agent.acp.AcpSessionMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.ui.components.SubagentActivityCard
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.PlanProgressCard
import ai.antigem.ui.components.FileDiffCard
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsGroupedCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyNativeChildHistorySheet(backend: AcpChatBackend, conversationId: String,
    initialLiveChildId: String? = null, onDismiss: () -> Unit) {
    val sessions by backend.sessions.collectAsState()
    val session = sessions[conversationId]
    val liveChildren = session?.nativeChildren.orEmpty()
    var liveChildId by remember(conversationId, initialLiveChildId) { mutableStateOf(initialLiveChildId) }
    var childId by remember(conversationId) { mutableStateOf<String?>(null) }
    var refresh by remember(conversationId) { mutableIntStateOf(0) }
    var snapshot by remember(conversationId, childId) { mutableStateOf<AgyNativeChildSnapshot?>(null) }
    var loading by remember(conversationId, childId) { mutableStateOf(true) }
    var failure by remember(conversationId, childId) { mutableStateOf<String?>(null) }
    LaunchedEffect(conversationId, childId, refresh, liveChildId) {
        if (liveChildId != null) return@LaunchedEffect
        snapshot = null
        loading = true
        failure = null
        try {
            snapshot = backend.inspectAgyNativeChildren(conversationId, childId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: "读取原生子会话失败"
        } finally {
            loading = false
        }
    }
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("原生子 Agent", style = MaterialTheme.typography.titleLarge)
            if (liveChildId != null) {
                DsButton(text = "返回列表", kind = DsButtonKind.OUTLINE,
                    modifier = Modifier.fillMaxWidth(), onClick = { liveChildId = null })
                val child = liveChildren.firstOrNull { it.sessionId == liveChildId }
                if (child == null) Text("当前连接未提供该子会话记录。", style = AntiGemDesign.typography.rowSubtitle)
                else AcpLiveChildDetails(child, liveChildren, onOpenChild = { liveChildId = it }) {
                    backend.cancelNativeChild(conversationId, child.sessionId)
                }
                return@Column
            }
            if (childId == null && (liveChildren.isNotEmpty() || session?.nativeSessionMessages?.isNotEmpty() == true)) {
                Text("ACP 原生会话", style = AntiGemDesign.typography.rowTitle)
                for (child in liveChildren) {
                    SubagentActivityCard(child.toActivity(), onOpenChild = { liveChildId = it })
                }
                session?.nativeSessionMessages.orEmpty().forEach { AcpDirectedMessageCard(it) }
                Text("本地记录（独立兼容来源）", style = AntiGemDesign.typography.rowTitle)
            }
            Text("只读本地记录 · 不启动或修改会话", style = AntiGemDesign.typography.rowSubtitle)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (childId != null) DsButton(text = "返回列表", kind = DsButtonKind.OUTLINE,
                    modifier = Modifier.weight(1f), onClick = { childId = null })
                DsButton(text = "刷新", kind = DsButtonKind.OUTLINE, enabled = !loading,
                    modifier = Modifier.weight(1f), onClick = { refresh++ })
            }
            if (loading) Text("读取原生记录…", style = AntiGemDesign.typography.rowSubtitle)
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error, style = AntiGemDesign.typography.rowSubtitle) }
            snapshot?.let { data ->
                if (data.unverifiedCount > 0) Text("另有 ${data.unverifiedCount} 条记录无法确认父子归属，未展示。",
                    style = AntiGemDesign.typography.rowSubtitle)
                if (data.children.isEmpty()) Text("未发现可确认的子会话记录。", style = AntiGemDesign.typography.rowSubtitle)
                for (child in data.children) {
                    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(child.role.ifBlank { child.typeName.ifBlank { "子 Agent" } }, style = AntiGemDesign.typography.rowTitle)
                            Text(child.sessionId, style = AntiGemDesign.typography.rowSubtitle)
                            Text(when (child.nativeState) {
                                "SUBAGENT_STATE_KILLED" -> "原生记录：已终止"
                                "SUBAGENT_STATE_ALIVE" -> "原生记录：存活，实时活动未知"
                                else -> "原生记录：${child.nativeState ?: "未知"}"
                            }, style = AntiGemDesign.typography.rowSubtitle)
                            if (child.prompt.isNotBlank()) Text(child.prompt, style = MaterialTheme.typography.bodyMedium)
                            Text("${child.launchTool} · ${child.launchToolId}", style = AntiGemDesign.typography.rowSubtitle)
                            if (childId == null) DsButton(text = "查看独立执行历史", kind = DsButtonKind.OUTLINE,
                                modifier = Modifier.fillMaxWidth(), onClick = { childId = child.sessionId })
                        }
                    }
                }
                if (childId != null) {
                    val history = data.history
                    if (history == null) Text("原生执行历史未生成或不可读取。", style = AntiGemDesign.typography.rowSubtitle)
                    else if (history.isEmpty()) Text("当前没有可读取的执行步骤。", style = AntiGemDesign.typography.rowSubtitle)
                    if (data.historyTruncated) Text("仅展示最近 64 KiB 的完整记录。", style = AntiGemDesign.typography.rowSubtitle)
                    if (data.skippedHistoryRecords > 0) Text("跳过 ${data.skippedHistoryRecords} 条不完整或无效记录。",
                        style = AntiGemDesign.typography.rowSubtitle)
                    history.orEmpty().forEach { entry ->
                        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val type = (entry["type"] as? JsonPrimitive)?.content ?: "原生步骤"
                                val status = (entry["status"] as? JsonPrimitive)?.content
                                Text(listOfNotNull(type, status).joinToString(" · "), style = AntiGemDesign.typography.rowTitle)
                                val fields = listOf("thinking" to "思考", "content" to "内容", "tool_calls" to "工具", "error" to "错误")
                                var displayed = false
                                for ((key, label) in fields) {
                                    val value = entry[key]?.takeUnless { it == JsonNull } ?: continue
                                    val text = if (value is JsonPrimitive) value.content else value.toString()
                                    if (text.isBlank()) continue
                                    displayed = true
                                    Text(label, style = AntiGemDesign.typography.rowSubtitle)
                                    Text(text, style = MaterialTheme.typography.bodyMedium)
                                }
                                if (!displayed) Text(entry.toString(), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun JsonObject.field(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun AcpNativeChildSession.stateLabel(): String {
    if (!connected) return "连接已断开 · 实时活动未知"
    val state = metadata["state"] as? JsonObject
    return when (state?.field("state")) {
        "running" -> "运行中"
        "requires_action" -> "等待操作"
        "idle" -> listOfNotNull("空闲", state?.field("stopReason")).joinToString(" · ")
        else -> "实时活动未知"
    }
}

internal fun AcpNativeChildSession.toActivity(): StructuredBlock.SubagentActivity {
    val state = metadata["state"] as? JsonObject
    val status = if (!connected) ExecutionState.UNKNOWN else when (state?.field("state")) {
        "running" -> ExecutionState.RUNNING
        "requires_action" -> ExecutionState.WAITING_INPUT
        "idle" -> when (state?.field("stopReason")) {
            "cancelled" -> ExecutionState.CANCELED
            "error" -> ExecutionState.FAILED
            else -> ExecutionState.UNKNOWN
        }
        else -> ExecutionState.UNKNOWN
    }
    return StructuredBlock.SubagentActivity(id = sessionId, nativeEventId = sessionId,
        childConversationId = sessionId, parentTaskId = parentId, status = status,
        role = metadata.field("title").orEmpty().ifBlank { "子 Agent" },
        agentType = stateLabel(), resultSummary = metadata.field("description").orEmpty())
}

@Composable
private fun AcpLiveChildDetails(child: AcpNativeChildSession, children: List<AcpNativeChildSession>,
    onOpenChild: (String) -> Unit, onCancel: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    var sending by remember(child.sessionId) { mutableStateOf(false) }
    var cancellationStatus by remember(child.sessionId) { mutableStateOf<String?>(null) }
    SubagentActivityCard(child.toActivity())
    val canCancel = child.connected && (child.metadata["capabilities"] as? JsonObject)?.get("cancel") is JsonObject
    if (canCancel) DsButton(text = "取消子会话当前工作", kind = DsButtonKind.OUTLINE,
        modifier = Modifier.fillMaxWidth(), enabled = !sending, onClick = {
            scope.launch {
                sending = true
                cancellationStatus = null
                try {
                    onCancel()
                    cancellationStatus = "已发送取消请求；等待原生状态确认。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    cancellationStatus = failure.message ?: "取消发送失败"
                } finally {
                    sending = false
                }
            }
        })
    cancellationStatus?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
    Text("会话：${child.sessionId}", style = AntiGemDesign.typography.rowSubtitle)
    Text("父会话：${child.parentId}", style = AntiGemDesign.typography.rowSubtitle)
    child.metadata.field("cwd")?.let { Text("工作目录：$it", style = AntiGemDesign.typography.rowSubtitle) }
    child.metadata["additionalDirectories"]?.let { Text("附加目录：$it", style = AntiGemDesign.typography.rowSubtitle) }
    if (child.currentUpdates.isNotEmpty() || child.historicalUpdates.isNotEmpty()) {
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (child.currentUpdates.isNotEmpty()) {
                    Text("当前原生配置与用量", style = AntiGemDesign.typography.rowTitle)
                    child.currentUpdates.values.forEach { Text(it.toString(), style = AntiGemDesign.typography.rowSubtitle) }
                }
                if (child.historicalUpdates.isNotEmpty()) {
                    Text("历史配置与用量（非当前值）", style = AntiGemDesign.typography.rowTitle)
                    child.historicalUpdates.values.forEach { Text(it.toString(), style = AntiGemDesign.typography.rowSubtitle) }
                }
            }
        }
    }
    Text("独立会话记录 · 工具状态为最后一次原生报告", style = AntiGemDesign.typography.rowTitle)
    if (child.entries.isEmpty()) Text("Agent 尚未公开执行记录。", style = AntiGemDesign.typography.rowSubtitle)
    child.entries.forEach { entry ->
        when (entry) {
            is AcpNativeChildEntry.Directed -> AcpDirectedMessageCard(entry.message)
            is AcpNativeChildEntry.Message -> {
                val message = entry.message
                key(message.id) {
                    message.thoughtText?.takeIf { it.isNotBlank() }?.let {
                        ThinkingAccordion(thoughtText = it, durationMs = null, isStreaming = false)
                    }
                    if (message.content.isNotBlank()) DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(message.role.name, style = AntiGemDesign.typography.rowSubtitle)
                            Text(message.content, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    for (tool in message.toolCalls) {
                        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(tool.name, style = AntiGemDesign.typography.rowTitle)
                                Text("最后报告：${tool.status} · ${tool.id}", style = AntiGemDesign.typography.rowSubtitle)
                                if (tool.command.isNotBlank()) Text(tool.command, style = MaterialTheme.typography.bodyMedium)
                                if (tool.output.isNotBlank()) Text(tool.output, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    message.structuredBlocks.forEach { block ->
                        when (block) {
                            is StructuredBlock.PlanProgress -> PlanProgressCard(block.copy(
                                status = if (child.connected) block.status else ExecutionState.UNKNOWN))
                            is StructuredBlock.FileDiff -> FileDiffCard(block.copy(
                                status = if (child.connected) block.status else ExecutionState.UNKNOWN))
                            is StructuredBlock.SubagentActivity -> {
                                val linked = children.firstOrNull { it.sessionId == block.childConversationId }
                                val display = linked?.toActivity() ?: block.copy(status = ExecutionState.UNKNOWN)
                                SubagentActivityCard(display, onOpenChild = onOpenChild.takeIf { linked != null })
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AcpDirectedMessageCard(message: AcpSessionMessage) {
    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("会话间消息", style = AntiGemDesign.typography.rowTitle)
            Text("${message.fields.field("senderSessionId") ?: "发送方未知"} → ${message.fields.field("recipientSessionId") ?: "接收方未知"}",
                style = AntiGemDesign.typography.rowSubtitle)
            (message.fields["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { content ->
                val type = content.field("type") ?: "unknown"
                Text(if (type == "text") content.field("text").orEmpty() else "[$type]",
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
