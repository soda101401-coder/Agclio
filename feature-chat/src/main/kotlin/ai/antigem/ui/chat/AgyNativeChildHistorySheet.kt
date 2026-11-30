package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AgyNativeChildSnapshot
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyNativeChildHistorySheet(backend: AcpChatBackend, conversationId: String, onDismiss: () -> Unit) {
    var childId by remember(conversationId) { mutableStateOf<String?>(null) }
    var refresh by remember(conversationId) { mutableIntStateOf(0) }
    var snapshot by remember(conversationId, childId) { mutableStateOf<AgyNativeChildSnapshot?>(null) }
    var loading by remember(conversationId, childId) { mutableStateOf(true) }
    var failure by remember(conversationId, childId) { mutableStateOf<String?>(null) }
    LaunchedEffect(conversationId, childId, refresh) {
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
