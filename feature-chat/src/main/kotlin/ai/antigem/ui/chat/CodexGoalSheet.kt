package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusPill
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private fun formatElapsedCompact(seconds: Long): String {
    if (seconds <= 0L) return "0s"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${s}s"
        else -> "${s}s"
    }
}

private fun formatTokensCompact(count: Long): String = when {
    count >= 1_000_000L -> String.format("%.2fM", count / 1_000_000.0)
    count >= 1_000L -> String.format("%.1fK", count / 1_000.0)
    else -> count.toString()
}

/**
 * Native goal management. Checklist progress is reported independently by the agent.
 */
@Composable
internal fun CodexGoalCardContent(
    backend: CodexChatBackend,
    conversationId: String,
    onDismiss: () -> Unit
) {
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

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm + 2.dp)
    ) {
        if (busy) DsLoadingRow(label = "正在同步执行目标…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        if (goal == null || editing) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (goal == null) "设定执行目标" else "调整执行目标",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                if (goal != null) {
                    DsButton(
                        text = "取消",
                        kind = DsButtonKind.TEXT,
                        size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                        onClick = { editing = false; confirmClear = false }
                    )
                }
            }
            DsTextField(
                value = objective,
                onValueChange = { objective = it },
                label = "执行目标",
                placeholder = "描述要解决的问题与可验证的完成条件…",
                singleLine = false,
                minLines = 3,
                maxLines = 5,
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
                text = if (goal == null) "设定并执行" else "保存并继续",
                kind = DsButtonKind.PRIMARY,
                enabled = loaded && !busy && objective.isNotBlank() && validBudget,
                minHeight = 36.dp,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    backend.goalAction(objective, objective = true, tokenBudget = parsedBudget)
                    editing = false
                }
            )
            return@Column
        }

        // Single-row compact status & telemetry header
        val tone = when (goal.status) {
            "active" -> DsStatusTone.NEUTRAL
            "complete" -> DsStatusTone.SUCCESS
            "blocked", "usageLimited", "budgetLimited" -> DsStatusTone.WARNING
            else -> DsStatusTone.NEUTRAL
        }
        val statusLabel = when (goal.status) {
            "active" -> "进行中"
            "paused" -> "已暂停"
            "blocked" -> "受阻"
            "usageLimited" -> "额度受限"
            "budgetLimited" -> "预算受限"
            "complete" -> "已完成"
            else -> goal.status
        }
        val tokText = goal.tokenBudget?.let { "${formatTokensCompact(goal.tokensUsed)} / ${formatTokensCompact(it)}" }
            ?: formatTokensCompact(goal.tokensUsed)

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            DsStatusPill(
                label = statusLabel,
                tone = tone,
                lifecycleDot = true
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    "$tokText · ${formatElapsedCompact(goal.timeUsedSeconds)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = "刷新",
                    loading = busy,
                    enabled = !busy,
                    onClick = { backend.goalAction("status", quiet = true) }
                )
            }
        }

        if (!loaded && !busy && error == null) {
            DsHintBanner(text = "目标状态尚未确认，点右上角刷新。")
        }

        // Objective body text
        Text(
            text = goal.objective.ifBlank { "未填写目标描述" },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        // Thin 2.5dp budget progress bar when budget is set
        val tokenLimit = goal.tokenBudget
        if (tokenLimit != null && tokenLimit > 0L) {
            val ratio = (goal.tokensUsed.toFloat() / tokenLimit.toFloat()).coerceIn(0f, 1f)
            DsProgress(
                progress = ratio,
                tone = tone,
                trackHeight = 3.dp,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Compact bottom action bar with inline two-tap clear confirmation
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (goal.status != "complete") {
                    DsButton(
                        text = if (goal.status == "active") "暂停" else "恢复",
                        kind = DsButtonKind.PRIMARY,
                        size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                        enabled = loaded && !busy,
                        onClick = {
                            confirmClear = false
                            backend.goalAction(if (goal.status == "active") "pause" else "resume")
                        }
                    )
                }
                DsButton(
                    text = "编辑",
                    kind = DsButtonKind.TEXT,
                    size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                    enabled = loaded && !busy,
                    onClick = {
                        confirmClear = false
                        editing = true
                    }
                )
            }
            if (confirmClear) {
                DsButton(
                    text = "确认清除？",
                    kind = DsButtonKind.DANGER,
                    size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                    enabled = loaded && !busy,
                    onClick = {
                        confirmClear = false
                        backend.goalAction("clear")
                    }
                )
            } else {
                DsButton(
                    text = "清除",
                    kind = DsButtonKind.TEXT,
                    size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                    enabled = loaded && !busy,
                    onClick = { confirmClear = true }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexGoalSheet(backend: CodexChatBackend, conversationId: String, onDismiss: () -> Unit) {
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        CodexGoalCardContent(backend = backend, conversationId = conversationId, onDismiss = onDismiss)
    }
}
