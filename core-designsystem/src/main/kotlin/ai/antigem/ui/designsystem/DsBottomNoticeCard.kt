package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow

/** Optional follow-up to an informational notice, not an approval or forced decision. */
data class DsBottomNoticeAction(
    val label: String,
    val icon: ImageVector? = null,
    val onClick: () -> Unit,
)

/** A local receipt: only one chosen action may run after the shared landing. */
internal class DsBottomNoticeExit {
    var closing by mutableStateOf(false)
        private set
    private var pendingAction: (() -> Unit)? = null
    private var completed = false

    fun request(action: (() -> Unit)?, dismissSheet: () -> Unit) {
        if (closing || completed) return
        closing = true
        pendingAction = action
        dismissSheet()
    }

    fun started() { closing = true }

    fun complete(onDismiss: () -> Unit) {
        if (completed) return
        completed = true
        closing = true
        val action = pendingAction
        pendingAction = null
        onDismiss()
        action?.invoke()
    }
}

internal fun bottomNoticePreview(lines: List<String>): String {
    val rows = lines.asSequence().flatMap { it.lineSequence() }.take(4).toList()
    val preview = rows.take(3).joinToString("\n")
    return if (rows.size > 3) "$preview…" else preview
}

/**
 * Notification-first bottom card. Key it by its event/owner and provide a concise,
 * decision-safe summary and real optional details. Overflow promotes the same shell.
 */
@Composable
fun DsBottomNoticeCard(
    title: String,
    summary: String,
    onDismiss: () -> Unit,
    dismissLabel: String? = null,
    logPreview: List<String> = emptyList(),
    detailsLabel: String? = null,
    onDetails: (() -> Unit)? = null,
    actions: List<DsBottomNoticeAction> = emptyList(),
) {
    val exit = remember { DsBottomNoticeExit() }
    val dismiss by rememberUpdatedState(onDismiss)
    // Snapshot, not a growing live-log viewport.
    val preview = remember { bottomNoticePreview(logPreview) }
    val hasDetails = !detailsLabel.isNullOrBlank() && onDetails != null
    DsSnapBottomSheet(
        onDismiss = { exit.complete(dismiss) },
        onCloseStarted = exit::started,
        heightPolicy = if (actions.size <= 3) DsSheetHeightPolicy.CONTENT_FIT else DsSheetHeightPolicy.STANDARD,
    ) { dismissSheet ->
        DsSheetScrollColumn(
            contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.xl, vertical = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Text(
                title,
                modifier = Modifier.fillMaxWidth().semantics { heading() },
                style = AgclioDesign.typography.pageTitle.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            if (summary.isNotBlank()) {
                Text(
                    summary, Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (preview.isNotBlank()) {
                Text(
                    preview, Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hasDetails) {
                DsButton(
                    detailsLabel.orEmpty(),
                    onClick = { exit.request(onDetails, dismissSheet) },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.TEXT, size = DsButtonSize.STANDARD,
                    inputEnabled = !exit.closing,
                )
            }
            if (actions.size <= 3) {
                DsActionGroup(
                    actions.map { action ->
                        DsAction(action.label, onClick = { exit.request(action.onClick, dismissSheet) },
                            leadingIcon = action.icon)
                    },
                    inputEnabled = !exit.closing,
                )
            } else {
                // Invalid short-notice density uses a normal sheet without hiding an action.
                actions.forEach { action ->
                    DsButton(
                        action.label,
                        onClick = { exit.request(action.onClick, dismissSheet) },
                        modifier = Modifier.fillMaxWidth(),
                        kind = DsButtonKind.SECONDARY, leadingIcon = action.icon,
                        inputEnabled = !exit.closing,
                    )
                }
            }
            if (!dismissLabel.isNullOrBlank()) {
                DsButton(
                    dismissLabel,
                    onClick = { exit.request(null, dismissSheet) },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.SECONDARY, inputEnabled = !exit.closing,
                )
            }
        }
    }
}
