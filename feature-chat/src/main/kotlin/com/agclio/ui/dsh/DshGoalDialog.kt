package com.agclio.ui.dsh

import com.agclio.ui.designsystem.DsJoinedActionPair
import com.agclio.ui.designsystem.DsAction
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsInlineHint
import com.agclio.ui.designsystem.DsSheetScrollColumn
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBarIconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** Adaptive bottom sheet for viewing and managing the active DSH goal without truncating its text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DshGoalDialog(
    goal: com.agclio.protocol.dsh.DshGoalState?,
    onEditGoal: suspend (String) -> Result<com.agclio.protocol.dsh.DshGoalState?>,
    onPauseGoal: suspend () -> Result<com.agclio.protocol.dsh.DshGoalState?>,
    onResumeGoal: suspend () -> Result<com.agclio.protocol.dsh.DshGoalState?>,
    onClearGoal: suspend () -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var editDraft by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val current = goal?.takeIf { it.isVisible }
    val submitEdit: () -> Unit = {
        val trimmed = editDraft.trim()
        if (trimmed.isNotEmpty() && !busy) {
            scope.launch {
                busy = true
                errorMsg = null
                onEditGoal(trimmed)
                    .onSuccess { editing = false }
                    .onFailure { errorMsg = it.message ?: resources.getString(R.string.agclio_dsh_goal_save_failed) }
                busy = false
            }
        }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        title = stringResource(R.string.agclio_dsh_current_goal),
        headerActions = if (current != null && editing) {
            {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.agclio_dsh_goal_save),
                    enabled = !busy && editDraft.isNotBlank(),
                    contentColor = MaterialTheme.colorScheme.primary,
                    onClick = submitEdit,
                )
            }
        } else null,
    ) {
        BackHandler(enabled = editing) { editing = false }
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.lg,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {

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
                    "paused" -> stringResource(R.string.agclio_dsh_goal_paused) to DsStatusTone.WARNING
                    "blocked" -> stringResource(R.string.agclio_dsh_goal_blocked) to DsStatusTone.DANGER
                    else -> stringResource(R.string.agclio_dsh_goal_in_progress) to DsStatusTone.SUCCESS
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
                                    placeholder = stringResource(R.string.agclio_dsh_goal_objective_hint),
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
                            DsInlineHint(
                                text = err,
                                tone = DsStatusTone.DANGER,
                            )
                        }
                    }
                }

                if (!editing) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    ) {
                        val isPaused = current.phase == "paused"
                        DsJoinedActionPair(
                            first = DsAction(
                                label = if (isPaused) stringResource(R.string.agclio_dsh_goal_resume) else stringResource(R.string.agclio_dsh_goal_pause),
                                leadingIcon = if (isPaused) DsRoundedIcons.Play else DsRoundedIcons.Pause,
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        errorMsg = null
                                        val res = if (isPaused) onResumeGoal() else onPauseGoal()
                                        res.onFailure { errorMsg = it.message ?: resources.getString(R.string.agclio_dsh_goal_action_failed) }
                                        busy = false
                                    }
                                }
                            ),
                            second = DsAction(
                                label = stringResource(R.string.agclio_dsh_goal_edit),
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
                            label = stringResource(R.string.agclio_dsh_goal_clear_title),
                            detail = stringResource(R.string.agclio_dsh_goal_clear_detail),
                            enabled = !busy,
                            onClick = { confirmClear = true },
                        )
                    }
                }
            }
        }
    }

    if (confirmClear) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_goal_clear_title),
            message = stringResource(R.string.agclio_dsh_goal_clear_message),
            confirmLabel = stringResource(R.string.agclio_dsh_goal_clear_action),
            dismissLabel = stringResource(android.R.string.cancel),
            destructive = true,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.launch {
                    busy = true
                    errorMsg = null
                    onClearGoal()
                        .onSuccess { onDismiss() }
                        .onFailure { errorMsg = it.message ?: resources.getString(R.string.agclio_dsh_goal_clear_failed) }
                    busy = false
                }
            },
        )
    }
}
