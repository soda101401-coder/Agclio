package ai.antigem.ui.dsh

import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** Adaptive bottom sheet for viewing and managing the active DSH goal without truncating its text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DshGoalDialog(backend: DshChatBackend, onDismiss: () -> Unit) {
    val goal by backend.goalState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var editDraft by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSheetHeader(title = stringResource(R.string.agclio_dsh_current_goal))

            val current = goal?.takeIf { it.isVisible }
            if (current == null) {
                DsGroupedCard {
                    Text(
                        text = stringResource(R.string.agclio_dsh_no_active_goal),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(AgclioDesign.spacing.md),
                    )
                }
            } else {
                val (phaseLabel, phaseTone) = when (current.phase) {
                    "paused" -> "已暂停" to DsStatusTone.WARNING
                    "blocked" -> "已阻塞" to DsStatusTone.DANGER
                    else -> "进行中" to DsStatusTone.SUCCESS
                }
                DsGroupedCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AgclioDesign.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsStatusPill(label = phaseLabel, tone = phaseTone)
                        DsMorphingContent(
                            targetState = editing,
                            modifier = Modifier.fillMaxWidth(),
                            direction = { from, to ->
                                if (!from && to) 1
                                else if (from && !to) -1
                                else 0
                            },
                            label = "dsh_goal_body",
                        ) { isEditing ->
                            if (isEditing) {
                                DsTextField(
                                    value = editDraft,
                                    onValueChange = { editDraft = it },
                                    placeholder = "输入当前目标",
                                    singleLine = false,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                Text(
                                    text = current.objective,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        errorMsg?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                DsMorphingContent(
                    targetState = editing,
                    modifier = Modifier.fillMaxWidth(),
                    direction = { from, to ->
                        if (!from && to) 1
                        else if (from && !to) -1
                        else 0
                    },
                    label = "dsh_goal_actions",
                ) { isEditing ->
                    if (isEditing) {
                        DsActionPair(
                            secondaryLabel = "取消",
                            primaryLabel = "保存目标",
                            secondaryEnabled = !busy,
                            primaryEnabled = !busy && editDraft.isNotBlank(),
                            onSecondary = {
                                editing = false
                                errorMsg = null
                            },
                            onPrimary = {
                                val trimmed = editDraft.trim()
                                if (trimmed.isEmpty()) return@DsActionPair
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    backend.editGoal(trimmed)
                                        .onSuccess { editing = false }
                                        .onFailure { errorMsg = it.message ?: "保存失败" }
                                    busy = false
                                }
                            }
                        )
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                        ) {
                            val isPaused = current.phase == "paused"
                            DsJoinedActionPair(
                                first = DsAction(
                                    label = if (isPaused) "恢复目标" else "暂停目标",
                                    leadingIcon = if (isPaused) DsRoundedIcons.Play else DsRoundedIcons.Pause,
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            errorMsg = null
                                            val res = if (isPaused) backend.resumeGoal() else backend.pauseGoal()
                                            res.onFailure { errorMsg = it.message ?: "操作失败" }
                                            busy = false
                                        }
                                    }
                                ),
                                second = DsAction(
                                    label = "编辑目标",
                                    leadingIcon = DsRoundedIcons.Edit,
                                    enabled = !busy,
                                    onClick = {
                                        editDraft = current.objective
                                        editing = true
                                        errorMsg = null
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )

                            DsDangerRow(
                                label = "清除当前目标",
                                detail = "清除后不再持续对齐此目标",
                                enabled = !busy,
                                onClick = { confirmClear = true },
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        DsConfirmDialog(
            title = "清除当前目标",
            message = "清除后 Agent 将不再按该目标约束后续回复，可随时重新设置。",
            confirmLabel = "清除",
            dismissLabel = "取消",
            destructive = true,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.launch {
                    busy = true
                    errorMsg = null
                    backend.clearGoal()
                        .onSuccess { onDismiss() }
                        .onFailure { errorMsg = it.message ?: "清除失败" }
                    busy = false
                }
            },
        )
    }
}
