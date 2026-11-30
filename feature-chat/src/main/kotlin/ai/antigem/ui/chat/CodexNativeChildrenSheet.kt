package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexNativeChildrenSheet(backend: CodexChatBackend, parentId: String, onDismiss: () -> Unit) {
    var child by remember(parentId) { mutableStateOf<CodexChatBackend.NativeChild?>(null) }
    var revision by remember(parentId) { mutableIntStateOf(0) }
    var inventory by remember(parentId) { mutableStateOf<CodexChatBackend.NativeChildInventory?>(null) }
    var history by remember(parentId, child?.id) { mutableStateOf<CodexChatBackend.NativeChildHistory?>(null) }
    var loading by remember(parentId, child?.id) { mutableStateOf(true) }
    var failure by remember(parentId, child?.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(backend, parentId, child?.id, revision) {
        val selected = child
        // Coalesce events while a read is in flight. The panel owns this collection;
        // no background polling or extra child thread subscription when closed.
        backend.nativeChildrenRevision.collect {
            loading = true
            failure = null
            try {
                if (selected == null) backend.nativeChildren(parentId).onSuccess { inventory = it }
                    .onFailure { failure = it.message ?: "读取原生子 Agent 失败" }
                else backend.nativeChildHistory(parentId, selected.id).onSuccess { history = it }
                    .onFailure { failure = it.message ?: "读取原生子会话失败" }
            } finally { loading = false }
            delay(1_000)
        }
    }
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(child?.title ?: "原生子 Agent", style = MaterialTheme.typography.titleLarge)
            Text("只读官方会话记录 · 收到原生活动事件后刷新；不接管或重新启动子 Agent", style = AntiGemDesign.typography.rowSubtitle)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (child != null) DsButton(text = "返回列表", kind = DsButtonKind.TEXT,
                    modifier = Modifier.weight(1f), onClick = { child = null })
                DsButton(text = "刷新", kind = DsButtonKind.TEXT, loading = loading, enabled = !loading,
                    modifier = Modifier.weight(1f), onClick = { revision++ })
            }
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            if (child == null) inventory?.let { data ->
                if (data.truncated) Text("已达到查询上限，可能还有其他子会话。", style = AntiGemDesign.typography.rowSubtitle)
                if (!loading && data.children.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = "未发现可确认的子 Agent。", kind = DsEmptyStateKind.INLINE)
                data.children.forEach { entry ->
                    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(entry.title, style = AntiGemDesign.typography.rowTitle)
                            Text(listOfNotNull(entry.role, entry.model, entry.status, if (entry.archived) "已归档" else null)
                                .joinToString(" · "), style = AntiGemDesign.typography.rowSubtitle)
                            Text(entry.id, style = AntiGemDesign.typography.rowSubtitle)
                            DsButton(text = "查看独立执行历史", kind = DsButtonKind.OUTLINE,
                                modifier = Modifier.fillMaxWidth(), onClick = { child = entry })
                        }
                    }
                }
            } else history?.let { data ->
                if (data.truncated) Text("仅展示最近 120 轮历史。", style = AntiGemDesign.typography.rowSubtitle)
                if (!loading && data.messages.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = "当前没有可读取的历史。", kind = DsEmptyStateKind.INLINE)
                data.messages.forEach { message ->
                    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(if (message.role == MessageRole.USER) "任务" else "Codex",
                                style = AntiGemDesign.typography.rowTitle)
                            SelectionContainer {
                                Text(message.content, style = MaterialTheme.typography.bodyMedium)
                            }
                            message.toolCalls.forEach { call ->
                                Text(call.name + " · " + call.status, style = AntiGemDesign.typography.rowSubtitle)
                            }
                        }
                    }
                }
            }
        }
    }
}
