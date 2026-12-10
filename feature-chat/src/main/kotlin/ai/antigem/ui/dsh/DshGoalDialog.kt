package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsContentDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** The DSH goal is available from the shared composer attachment menu, not a floating card. */
@Composable
internal fun DshGoalDialog(backend: DshChatBackend, onDismiss: () -> Unit) {
    val goal by backend.goalState.collectAsStateWithLifecycle()
    DsContentDialog(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md),
        ) {
            Text(
                text = stringResource(R.string.agclio_dsh_current_goal),
                style = MaterialTheme.typography.titleLarge,
            )
            val current = goal?.takeIf { it.isVisible }
            if (current == null) {
                Text(
                    text = stringResource(R.string.agclio_dsh_no_active_goal),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                DshGoalBar(
                    goal = current,
                    onEdit = { backend.editGoal(it) },
                    onPause = { backend.pauseGoal() },
                    onResume = { backend.resumeGoal() },
                    onClear = { backend.clearGoal() },
                )
            }
            DsButton(
                text = stringResource(R.string.accounts_ui_close),
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.align(Alignment.End),
                onClick = onDismiss,
            )
        }
    }
}
