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

private fun nativeChildStatusLabel(status: String): String = when (status) {
    "active" -> "运行中"
    "waitingOnApproval" -> "等待审批"
    "waitingOnUserInput" -> "等待回复"
    "completed" -> "已完成"
    "failed", "systemError" -> "失败"
    "interrupted" -> "已中断"
    "idle" -> "空闲"
    "notLoaded" -> "未加载"
    "unknown" -> "状态未知"
    else -> status
}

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
            child?.let {
                SelectionContainer { Text(it.id, style = AntiGemDesign.typography.rowSubtitle) }
                history?.let { observed ->
                    Text(nativeChildStatusLabel(observed.status), style = AntiGemDesign.typography.rowSubtitle)
                }
            }
            Text("只读官方会话记录 · 收到原生活动事件后刷新；不接管或重新启动子 Agent", style = AntiGemDesign.typography.rowSubtitle)
            DsActionGroup(actions = buildList {
                if (child != null) add(DsAction("返回列表", { child = null }, DsButtonKind.TEXT,
                    leadingIcon = DsRoundedIcons.Back))
                add(DsAction("刷新", { revision++ }, DsButtonKind.TEXT, enabled = !loading,
                    loading = loading, leadingIcon = DsRoundedIcons.Refresh))
            })
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            if (child == null) inventory?.let { data ->
                if (data.truncated) DsHintBanner(text = "已达到查询上限，可能还有其他子会话。", tone = DsStatusTone.WARNING)
                if (!loading && data.children.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = "未发现可确认的子 Agent。", kind = DsEmptyStateKind.INLINE)
                data.children.forEach { entry ->
                    DsCompactRow(
                        title = entry.title,
                        subtitle = listOfNotNull(entry.role, entry.model, nativeChildStatusLabel(entry.status), if (entry.archived) "已归档" else null).joinToString(" · "),
                        leading = { androidx.compose.material3.Icon(DsRoundedIcons.Hub, null) },
                        trailing = { androidx.compose.material3.Icon(DsRoundedIcons.Right, null) },
                        onClick = { child = entry }
                    )
                }
            } else history?.let { data ->
                if (data.truncated) DsHintBanner(text = "仅展示最近 120 轮历史。", tone = DsStatusTone.WARNING)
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
