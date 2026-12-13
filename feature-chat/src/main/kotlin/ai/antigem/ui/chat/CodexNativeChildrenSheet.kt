package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.AgclioDesign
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
internal fun CodexNativeChildrenSheet(backend: CodexChatBackend, parentId: String,
    initialChildId: String? = null, onDismiss: () -> Unit) {
    var childId by remember(parentId, initialChildId) { mutableStateOf(initialChildId) }
    var revision by remember(parentId) { mutableIntStateOf(0) }
    var inventory by remember(parentId) { mutableStateOf<CodexChatBackend.NativeChildInventory?>(null) }
    var history by remember(parentId, childId) { mutableStateOf<CodexChatBackend.NativeChildHistory?>(null) }
    var loading by remember(parentId, childId) { mutableStateOf(true) }
    var failure by remember(parentId, childId) { mutableStateOf<String?>(null) }
    LaunchedEffect(backend, parentId, childId, revision) {
        val selected = childId
        // Coalesce events while a read is in flight. The panel owns this collection;
        // no background polling or extra child thread subscription when closed.
        backend.nativeChildrenRevision.collect {
            loading = true
            failure = null
            try {
                if (selected == null) backend.nativeChildren(parentId).onSuccess { inventory = it }
                    .onFailure { failure = it.message ?: "读取原生子 Agent 失败" }
                else backend.nativeChildHistory(parentId, selected).onSuccess { history = it }
                    .onFailure { failure = it.message ?: "读取原生子会话失败" }
            } finally { loading = false }
            delay(1_000)
        }
    }
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            DsMorphingContent(
                targetState = childId,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to ->
                    if (from == null && to != null) 1
                    else if (from != null && to == null) -1
                    else 0
                },
                label = "codex_native_children_view",
            ) { selected ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(inventory?.children?.firstOrNull { it.id == selected }?.title
                        ?: if (selected == null) "原生子 Agent" else "子 Agent 会话", style = MaterialTheme.typography.titleLarge)
                    selected?.let {
                        SelectionContainer { Text(it, style = AgclioDesign.typography.rowSubtitle) }
                        history?.let { observed ->
                            Text(nativeChildStatusLabel(observed.status), style = AgclioDesign.typography.rowSubtitle)
                        }
                    }
                    Text("只读官方会话记录 · 收到原生活动事件后刷新；不接管或重新启动子 Agent", style = AgclioDesign.typography.rowSubtitle)
                    val topActions = buildList {
                        if (selected != null) add(DsAction("返回列表", { childId = null }, DsButtonKind.SECONDARY,
                            leadingIcon = DsRoundedIcons.Back))
                        if (failure != null) add(DsAction("重试", { revision++ }, DsButtonKind.SECONDARY, enabled = !loading,
                            loading = loading, leadingIcon = DsRoundedIcons.Refresh))
                    }
                    if (topActions.size == 2) {
                        DsJoinedActionPair(topActions[0], topActions[1], modifier = Modifier.fillMaxWidth())
                    } else if (topActions.size == 1) {
                        val action = topActions[0]
                        DsButton(
                            text = action.label,
                            kind = DsButtonKind.SECONDARY,
                            leadingIcon = action.leadingIcon,
                            enabled = action.enabled,
                            loading = action.loading,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = action.onClick
                        )
                    }
                    failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    if (selected == null) inventory?.let { data ->
                        if (data.truncated) DsHintBanner(text = "已达到查询上限，可能还有其他子会话。", tone = DsStatusTone.WARNING)
                        if (!loading && data.children.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = "未发现可确认的子 Agent。", kind = DsEmptyStateKind.INLINE)
                        data.children.forEach { entry ->
                            DsCompactRow(
                                title = entry.title,
                                subtitle = listOfNotNull(entry.role, entry.model, nativeChildStatusLabel(entry.status), if (entry.archived) "已归档" else null).joinToString(" · "),
                                leading = { androidx.compose.material3.Icon(DsRoundedIcons.Hub, null) },
                                trailing = { androidx.compose.material3.Icon(DsRoundedIcons.Right, null) },
                                onClick = { childId = entry.id }
                            )
                        }
                    } else history?.let { data ->
                        if (data.truncated) DsHintBanner(text = "仅展示最近 120 轮历史。", tone = DsStatusTone.WARNING)
                        if (!loading && data.messages.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = "当前没有可读取的历史。", kind = DsEmptyStateKind.INLINE)
                        data.messages.forEach { message ->
                            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(if (message.role == MessageRole.USER) "任务" else "Codex",
                                        style = AgclioDesign.typography.rowTitle)
                                    SelectionContainer {
                                        Text(message.content, style = MaterialTheme.typography.bodyMedium)
                                    }
                                    message.toolCalls.forEach { call ->
                                        Text(call.name + " · " + call.status, style = AgclioDesign.typography.rowSubtitle)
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
