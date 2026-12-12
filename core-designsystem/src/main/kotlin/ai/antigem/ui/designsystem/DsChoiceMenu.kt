package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
    val children: List<DsChoiceMenuOption> = emptyList(),
)

/**
 * The single public shape for "pick one of a few short options".
 *
 * It anchors next to the row it changes (M05), carries the shared selection check and owns the
 * loading / failure / empty states, so screens stop hand-rolling a content dialog or a full sheet
 * for a handful of words. Options with non-empty [DsChoiceMenuOption.children] drill into an
 * in-place submenu inside the same glass popup container. Long or searchable lists belong to
 * [DsContentSheet] instead.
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
    var activeSubmenuId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(expanded) {
        if (!expanded) activeSubmenuId = null
    }
    val hasNested = remember(options) { options.any { it.children.isNotEmpty() } }

    DsAnchoredPopup(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        maxMenuWidth = maxMenuWidth,
        fitContent = errorText == null && !hasNested,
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
            !hasNested -> {
                ChoiceMenuOptionList(
                    options = options,
                    selectedId = selectedId,
                    onSelect = onSelect,
                    onDismissRequest = onDismissRequest,
                    onOpenSubmenu = {},
                )
            }
            else -> {
                DsNestedPopupContent(
                    targetState = activeSubmenuId,
                    isForward = { from, to -> from == null && to != null },
                ) { submenuId ->
                    val parent = submenuId?.let { id -> options.firstOrNull { it.id == id } }
                    if (parent == null) {
                        ChoiceMenuOptionList(
                            options = options,
                            selectedId = selectedId,
                            onSelect = onSelect,
                            onDismissRequest = onDismissRequest,
                            onOpenSubmenu = { activeSubmenuId = it },
                        )
                    } else {
                        DsPopupBackHeader(
                            title = parent.label,
                            onBack = { activeSubmenuId = null },
                        )
                        ChoiceMenuOptionList(
                            options = parent.children,
                            selectedId = selectedId,
                            onSelect = onSelect,
                            onDismissRequest = onDismissRequest,
                            onOpenSubmenu = {},
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceMenuOptionList(
    options: List<DsChoiceMenuOption>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onDismissRequest: () -> Unit,
    onOpenSubmenu: (String) -> Unit,
) {
    options.forEach { option ->
        val isSubmenu = option.children.isNotEmpty()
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
            selected = if (isSubmenu) null else option.id == selectedId,
            trailingIcon = if (isSubmenu) {
                {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                    )
                }
            } else {
                null
            },
            enabled = option.enabled && (isSubmenu || option.id != selectedId),
            onClick = {
                if (isSubmenu) {
                    onOpenSubmenu(option.id)
                } else {
                    onSelect(option.id)
                    onDismissRequest()
                }
            },
        )
    }
}
