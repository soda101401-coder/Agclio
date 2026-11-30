package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexGoalSheet(backend: CodexChatBackend, conversationId: String, onDismiss: () -> Unit) {
    val snapshot by backend.goal.collectAsState()
    val busy by backend.goalBusy.collectAsState()
    val loaded by backend.goalLoaded.collectAsState()
    val error by backend.goalError.collectAsState()
    val goal = snapshot?.takeIf { it.threadId == conversationId }
    var objective by remember(conversationId, goal?.objective) { mutableStateOf(goal?.objective.orEmpty()) }
    var budget by remember(conversationId, goal?.tokenBudget) { mutableStateOf(goal?.tokenBudget?.toString().orEmpty()) }
    var confirmClear by remember(conversationId) { mutableStateOf(false) }
    val parsedBudget = budget.trim().toLongOrNull()
    val validBudget = budget.isBlank() || (parsedBudget != null && parsedBudget > 0)
    LaunchedEffect(conversationId) { backend.goalAction("status", quiet = true) }
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("持续目标", style = MaterialTheme.typography.titleLarge)
            if (goal != null) {
                val status = when (goal.status) {
                    "active" -> "进行中"
                    "paused" -> "已暂停"
                    "blocked" -> "受阻"
                    "usageLimited" -> "额度受限"
                    "budgetLimited" -> "预算受限"
                    "complete" -> "已完成"
                    else -> goal.status
                }
                DsStatusPill(label = status, tone = when (goal.status) {
                    "complete" -> DsStatusTone.SUCCESS
                    "blocked", "usageLimited", "budgetLimited" -> DsStatusTone.WARNING
                    else -> DsStatusTone.NEUTRAL
                })
                Text("${goal.tokensUsed} / ${goal.tokenBudget ?: "不限"} Token · ${goal.timeUsedSeconds} 秒",
                    style = AntiGemDesign.typography.rowSubtitle)
            }
            if (busy) DsLoadingRow(label = "正在处理持续目标…")
            if (!loaded && !busy && error == null)
                DsHintBanner(text = "目标状态尚未确认，请刷新。")
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            DsTextField(value = objective, onValueChange = { objective = it }, label = "目标",
                placeholder = "输入可验证的完成条件", singleLine = false, minLines = 3, maxLines = 6, enabled = !busy)
            DsTextField(value = budget, onValueChange = { budget = it }, label = "Token 预算",
                placeholder = "留空表示沿用默认或当前预算", isError = !validBudget, enabled = !busy)
            DsButton(text = if (goal == null) "创建并执行" else "更新并执行",
                kind = DsButtonKind.PRIMARY, enabled = loaded && !busy && objective.isNotBlank() && validBudget,
                modifier = Modifier.fillMaxWidth(), onClick = {
                    backend.goalAction(objective, objective = true, tokenBudget = parsedBudget)
                })
            if (goal != null) {
                DsActionGroup(actions = listOf(
                    DsAction(if (goal.status == "active") "暂停" else "恢复",
                        { backend.goalAction(if (goal.status == "active") "pause" else "resume") },
                        enabled = loaded && !busy && goal.status != "complete"),
                    DsAction("更新预算", { backend.goalAction("budget $parsedBudget") },
                        enabled = loaded && !busy && parsedBudget != null && parsedBudget > 0)
                ))
                DsButton(text = "清除目标", kind = DsButtonKind.OUTLINE, enabled = loaded && !busy,
                    modifier = Modifier.fillMaxWidth(), onClick = { confirmClear = true })
            }
            DsButton(text = "刷新", kind = DsButtonKind.TEXT, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), onClick = { backend.goalAction("status", quiet = true) })
        }
    }
    if (confirmClear) DsConfirmDialog(title = "清除持续目标", message = "移除当前目标；不会删除聊天记录。",
        confirmLabel = "清除", dismissLabel = "取消", destructive = true,
        confirmEnabled = loaded && !busy,
        onConfirm = { confirmClear = false; backend.goalAction("clear") }, onDismiss = { confirmClear = false })
}
