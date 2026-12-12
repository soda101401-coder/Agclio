package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One choice in a [DsAnchoredChoiceMenu]; labels stay short by contract. */
data class DsChoiceMenuOption(
    val id: String,
    val label: String,
    val subtitle: String? = null,
    val enabled: Boolean = true,
)

/**
 * The single public shape for "pick one of a few short options".
 *
 * It anchors next to the row it changes (M05), carries the shared selection check and owns the
 * loading / failure / empty states, so screens stop hand-rolling a content dialog or a full sheet
 * for a handful of words. Long or searchable lists belong to [DsContentSheet] instead.
 */
@Composable
fun DsAnchoredChoiceMenu(
    expanded: Boolean,
    options: List<DsChoiceMenuOption>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    maxMenuWidth: Dp = 240.dp,
    loading: Boolean = false,
    loadingLabel: String = "Loading…",
    errorText: String? = null,
    retryLabel: String = "Retry",
    onRetry: (() -> Unit)? = null,
    emptyText: String? = null,
) {
    DsAnchoredPopup(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        maxMenuWidth = maxMenuWidth,
        fitContent = errorText == null,
    ) {
        when {
            loading -> DsLoadingRow(loadingLabel)
            errorText != null -> {
                DsHintBanner(text = errorText, tone = DsStatusTone.DANGER)
                if (onRetry != null) {
                    DsActionItem(
                        text = { Text(retryLabel) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Refresh,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = onRetry,
                    )
                }
            }
            options.isEmpty() -> {
                if (!emptyText.isNullOrBlank()) {
                    Text(
                        text = emptyText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            horizontal = AgclioDesign.spacing.md,
                            vertical = AgclioDesign.spacing.sm,
                        ),
                    )
                }
            }
            else -> options.forEach { option ->
                DsActionItem(
                    text = {
                        Column {
                            Text(
                                text = option.label,
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            option.subtitle?.takeIf { it.isNotBlank() }?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    selected = option.id == selectedId,
                    enabled = option.enabled && option.id != selectedId,
                    onClick = {
                        onSelect(option.id)
                        onDismissRequest()
                    },
                )
            }
        }
    }
}
