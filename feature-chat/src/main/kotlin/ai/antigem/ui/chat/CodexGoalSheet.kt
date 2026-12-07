package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private fun formatElapsed(seconds: Long): String {
    if (seconds <= 0L) return "0 秒"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return when {
        h > 0 -> "${h}小时 ${m}分"
        m > 0 -> "${m}分 ${s}秒"
        else -> "${s}秒"
    }
}

private fun formatTokens(count: Long): String = when {
    count >= 1_000_000L -> String.format("%.2fM", count / 1_000_000.0)
    count >= 1_000L -> String.format("%.1fK", count / 1_000.0)
    else -> count.toString()
}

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
    var editing by remember(conversationId, goal == null) { mutableStateOf(goal == null) }
    var confirmClear by remember(conversationId) { mutableStateOf(false) }

    val parsedBudget = budget.trim().toLongOrNull()
    val validBudget = budget.isBlank() || (parsedBudget != null && parsedBudget > 0)

    LaunchedEffect(conversationId) { backend.goalAction("status", quiet = true) }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header: title + status pill + refresh icon
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "执行目标",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                if (goal != null) {
                    val statusLabel = when (goal.status) {
                        "active" -> "进行中"
                        "paused" -> "已暂停"
                        "blocked" -> "受阻"
                        "usageLimited" -> "额度受限"
                        "budgetLimited" -> "预算受限"
                        "complete" -> "已完成"
                        else -> goal.status
                    }
                    DsStatusPill(
                        label = statusLabel,
                        tone = when (goal.status) {
                            "active" -> DsStatusTone.INFO
                            "complete" -> DsStatusTone.SUCCESS
                            "blocked", "usageLimited", "budgetLimited" -> DsStatusTone.WARNING
                            else -> DsStatusTone.NEUTRAL
                        },
                        lifecycleDot = true
                    )
                }
                DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = "刷新",
                    loading = busy,
                    enabled = !busy,
                    onClick = { backend.goalAction("status", quiet = true) }
                )
            }

            if (busy) DsLoadingRow(label = "正在同步执行目标…")
            if (!loaded && !busy && error == null) {
                DsHintBanner(text = "目标状态尚未确认，点右上角刷新。")
            }
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

            // Standalone current-problem overview card when a goal exists
            if (goal != null) {
                DsGroupedCard(containerColor = dsGroupedCardColor()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "正在解决的问题",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = goal.objective.ifBlank { "未填写目标描述" },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        DsHairlineDivider()
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val budgetLabel = goal.tokenBudget?.let { "${formatTokens(goal.tokensUsed)} / ${formatTokens(it)}" }
                                ?: "${formatTokens(goal.tokensUsed)} · 预算不限"
                            Text(
                                "Token：$budgetLabel",
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "耗时 ${formatElapsed(goal.timeUsedSeconds)}",
                                style = AntiGemDesign.typography.rowSubtitle,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val tokenLimit = goal.tokenBudget
                        if (tokenLimit != null && tokenLimit > 0L) {
                            val ratio = (goal.tokensUsed.toFloat() / tokenLimit.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { ratio },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(999.dp))
                            )
                        }
                    }
                }

                // Primary control bar: Pause/Resume + Edit toggle + Clear
                DsActionGroup(
                    actions = buildList {
                        if (goal.status != "complete") {
                            add(
                                DsAction(
                                    label = if (goal.status == "active") "暂停执行" else "恢复执行",
                                    onClick = { backend.goalAction(if (goal.status == "active") "pause" else "resume") },
                                    kind = DsButtonKind.PRIMARY,
                                    enabled = loaded && !busy
                                )
                            )
                        }
                        add(
                            DsAction(
                                label = if (editing) "收起编辑" else "调整目标",
                                onClick = { editing = !editing },
                                kind = DsButtonKind.OUTLINE,
                                enabled = loaded && !busy
                            )
                        )
                        add(
                            DsAction(
                                label = "清除",
                                onClick = { confirmClear = true },
                                kind = DsButtonKind.DANGER,
                                enabled = loaded && !busy
                            )
                        )
                    }
                )
            }

            // Collapsible editor (auto-open when no goal is set yet)
            DsExpandableContent(expanded = editing || goal == null) {
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    DsTextField(
                        value = objective,
                        onValueChange = { objective = it },
                        label = "执行目标",
                        placeholder = "描述要解决的问题与可验证的完成条件…",
                        singleLine = false,
                        minLines = 3,
                        maxLines = 6,
                        enabled = !busy,
                        colors = dsTextFieldColors(dsGroupedCardColor())
                    )
                    DsTextField(
                        value = budget,
                        onValueChange = { budget = it.filter(Char::isDigit) },
                        label = "Token 预算（可选）",
                        placeholder = "留空表示不限或沿用当前预算",
                        isError = !validBudget,
                        enabled = !busy,
                        colors = dsTextFieldColors(dsGroupedCardColor())
                    )
                    DsButton(
                        text = if (goal == null) "设定并开始执行" else "保存并更新目标",
                        kind = DsButtonKind.PRIMARY,
                        enabled = loaded && !busy && objective.isNotBlank() && validBudget,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            backend.goalAction(objective, objective = true, tokenBudget = parsedBudget)
                            editing = false
                        }
                    )
                }
            }
        }
    }

    if (confirmClear) {
        DsConfirmDialog(
            title = "清除执行目标",
            message = "移除当前会话的执行目标；不会删除聊天记录。",
            confirmLabel = "清除",
            dismissLabel = "取消",
            destructive = true,
            confirmEnabled = loaded && !busy,
            onConfirm = {
                confirmClear = false
                backend.goalAction("clear")
            },
            onDismiss = { confirmClear = false }
        )
    }
}
