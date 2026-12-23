package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.CodexGoalV2
import kotlinx.coroutines.launch
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.res.stringResource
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
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CodexGoalCardContent(
    snapshot: CodexGoalV2?,
    busy: Boolean,
    loaded: Boolean,
    error: String?,
    conversationId: String,
    onDismiss: () -> Unit,
    onDispatch: (argument: String, forceObjective: Boolean, tokenBudget: Long?) -> Unit,
    onRetryStatus: () -> Unit,
    onRequestClear: () -> Unit = {}
) {
    val goal = snapshot?.takeIf { it.threadId == conversationId }

    var objective by remember(conversationId, goal?.objective) { mutableStateOf(goal?.objective.orEmpty()) }
    var budget by remember(conversationId, goal?.tokenBudget) { mutableStateOf(goal?.tokenBudget?.toString().orEmpty()) }
    var editing by remember(conversationId, goal == null) { mutableStateOf(goal == null) }

    val parsedBudget = budget.trim().toLongOrNull()
    val validBudget = budget.isBlank() || (parsedBudget != null && parsedBudget > 0)

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AgclioDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm + 2.dp)
    ) {
        if (busy) DsLoadingRow(label = stringResource(R.string.chat_codex_goal_syncing))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        DsMorphingContent(
            targetState = goal == null || editing,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to ->
                if (!from && to) 1
                else if (from && !to) -1
                else 0
            },
            label = "codex_goal_mode",
        ) { editMode ->
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm + 2.dp)
        ) {
        if (editMode || goal == null) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                Text(
                    text = if (goal == null) stringResource(R.string.chat_codex_goal_set)
                    else stringResource(R.string.chat_codex_goal_edit),
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                if (goal != null) {
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        modifier = Modifier.align(Alignment.CenterVertically),
                        kind = DsButtonKind.TEXT,
                        size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                        onClick = { editing = false }
                    )
                }
            }
            DsTextField(
                value = objective,
                onValueChange = { objective = it },
                label = stringResource(R.string.chat_codex_goal_objective),
                placeholder = stringResource(R.string.chat_codex_goal_objective_hint),
                singleLine = false,
                minLines = 3,
                maxLines = 5,
                enabled = !busy,
                colors = dsTextFieldColors(dsGroupedCardColor())
            )
            DsTextField(
                value = budget,
                onValueChange = { budget = it.filter(Char::isDigit) },
                label = stringResource(R.string.chat_codex_goal_budget),
                supportingText = stringResource(R.string.chat_codex_goal_budget_hint),
                isError = !validBudget,
                enabled = !busy,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                ),
                colors = dsTextFieldColors(dsGroupedCardColor())
            )
            DsButton(
                text = if (goal == null) stringResource(R.string.chat_codex_goal_start)
                    else stringResource(R.string.chat_codex_goal_save_resume),
                kind = DsButtonKind.PRIMARY,
                enabled = loaded && !busy && objective.isNotBlank() && validBudget,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onDispatch(objective, true, parsedBudget)
                    editing = false
                }
            )
        } else {

        // Keep status and telemetry readable when they cannot fit side by side.
        val tone = when (goal.status) {
            "active" -> DsStatusTone.NEUTRAL
            "complete" -> DsStatusTone.SUCCESS
            "blocked", "usageLimited", "budgetLimited" -> DsStatusTone.WARNING
            else -> DsStatusTone.NEUTRAL
        }
        val statusLabel = when (goal.status) {
            "active" -> stringResource(R.string.chat_codex_goal_active)
            "paused" -> stringResource(R.string.chat_codex_goal_paused)
            "blocked" -> stringResource(R.string.chat_codex_goal_blocked)
            "usageLimited" -> stringResource(R.string.chat_codex_goal_usage_limited)
            "budgetLimited" -> stringResource(R.string.chat_codex_goal_budget_limited)
            "complete" -> stringResource(R.string.chat_codex_goal_complete)
            else -> goal.status
        }
        val tokText = goal.tokenBudget?.let { "${formatTokensCompact(goal.tokensUsed)} / ${formatTokensCompact(it)}" }
            ?: formatTokensCompact(goal.tokensUsed)

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            DsStatusPill(
                label = statusLabel,
                tone = tone,
                modifier = Modifier.align(Alignment.CenterVertically)
            )
            Text(
                text = "$tokText · ${formatElapsedCompact(goal.timeUsedSeconds)}",
                modifier = Modifier.align(Alignment.CenterVertically),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (!loaded && !busy && error == null) {
            DsHintBanner(
                text = stringResource(R.string.chat_codex_goal_unconfirmed),
                actionLabel = stringResource(R.string.chat_screen_retry),
                onAction = onRetryStatus
            )
        }

        // Objective body text
        Text(
            text = goal.objective.ifBlank { stringResource(R.string.chat_codex_goal_no_objective) },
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
                modifier = Modifier.fillMaxWidth()
            )
        }

        val beginEditing: () -> Unit = {
            objective = goal.objective
            budget = goal.tokenBudget?.toString().orEmpty()
            editing = true
        }
        if (goal.status != "complete") {
            DsActionPair(
                secondaryLabel = stringResource(R.string.chat_codex_goal_edit_short),
                primaryLabel = if (goal.status == "active") stringResource(R.string.chat_codex_goal_pause)
                    else stringResource(R.string.chat_codex_goal_resume),
                secondaryEnabled = loaded && !busy,
                primaryEnabled = loaded && !busy,
                onSecondary = beginEditing,
                onPrimary = {
                    onDispatch(if (goal.status == "active") "pause" else "resume", false, null)
                }
            )
        } else {
            DsButton(
                text = stringResource(R.string.chat_codex_goal_edit),
                kind = DsButtonKind.SECONDARY,
                enabled = loaded && !busy,
                modifier = Modifier.fillMaxWidth(),
                onClick = beginEditing
            )
        }
        DsDangerRow(
            label = stringResource(R.string.chat_codex_goal_clear_action),
            icon = DsRoundedIcons.Delete,
            enabled = loaded && !busy,
            onClick = onRequestClear
        )
        }
        }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexGoalSheet(
    conversationId: String,
    remoteGoal: CodexSessionFacade.NativeGoal?,
    remoteBusy: Boolean,
    remoteLoaded: Boolean,
    remoteError: String?,
    onGoalAction: (argument: String, objective: Boolean, tokenBudget: Long?, quiet: Boolean) -> Unit,
    onDispatchGoal: suspend (id: String, argument: String, objective: Boolean, budget: Long?) -> Result<CodexSessionFacade.NativeGoal?>,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var snapshot by remember(conversationId) { mutableStateOf<CodexGoalV2?>(null) }
    var busy by remember(conversationId) { mutableStateOf(false) }
    var loaded by remember(conversationId) { mutableStateOf(false) }
    var error by remember(conversationId) { mutableStateOf<String?>(null) }
    var confirmClear by remember(conversationId) { mutableStateOf(false) }

    val remote = AuthPreferences.isRemoteEndpoint()
    fun CodexSessionFacade.NativeGoal.toView() =
        CodexGoalV2(threadId, objective, status, tokenBudget, tokensUsed, timeUsedSeconds)

    fun dispatch(argument: String, forceObjective: Boolean = false, tokenBudget: Long? = null, quiet: Boolean = false) {
        if (remote) {
            onGoalAction(argument, forceObjective, tokenBudget, quiet)
            return
        }
        scope.launch {
            if (busy) return@launch
            busy = true
            if (!quiet) error = null
            try {
                onDispatchGoal(conversationId, argument, forceObjective, tokenBudget)
                    .onSuccess { goal ->
                        snapshot = goal?.toView()
                        loaded = true
                        error = null
                    }.onFailure { err ->
                        loaded = false
                        error = err.message ?: "Codex goal request failed"
                    }
            } finally { busy = false }
        }
    }

    LaunchedEffect(conversationId) { dispatch("status", quiet = true) }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        CodexGoalCardContent(
            snapshot = if (remote) remoteGoal?.toView() else snapshot,
            busy = if (remote) remoteBusy else busy,
            loaded = if (remote) remoteLoaded else loaded,
            error = if (remote) remoteError else error,
            conversationId = conversationId,
            onDismiss = onDismiss,
            onDispatch = { arg, forceObj, budget -> dispatch(arg, forceObj, budget) },
            onRetryStatus = { dispatch("status", quiet = true) },
            onRequestClear = { confirmClear = true }
        )
    }
    if (confirmClear) {
        DsConfirmDialog(
            title = stringResource(R.string.chat_codex_goal_clear_title),
            message = stringResource(R.string.chat_codex_goal_clear_warning),
            confirmLabel = stringResource(R.string.chat_codex_goal_clear_confirm),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                dispatch("clear")
            }
        )
    }
}
