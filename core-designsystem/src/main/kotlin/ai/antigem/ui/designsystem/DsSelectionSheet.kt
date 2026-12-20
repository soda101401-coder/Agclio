package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * FlClash-aligned searchable long-list selection sheet (`SelectionSheet<T>` equivalent).
 *
 * Automatically reveals [DsCompactSearchField] when [items] reaches [searchMinItemCount] (default 10),
 * renders selectable rows via [DsChoiceRow], and closes immediately on tap without a sticky footer CTA.
 */
@Composable
fun <T> DsSelectionSheet(
    title: String,
    items: List<T>,
    selectedItem: T?,
    itemLabel: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    itemSubtitle: ((T) -> String?)? = null,
    itemBadge: ((T) -> String?)? = null,
    itemIcon: ((T) -> ImageVector?)? = null,
    itemKey: ((T) -> Any)? = null,
    searchPlaceholder: String = "Search",
    clearSearchDescription: String = "Clear",
    emptyTitle: String = "No matching items",
    searchMinItemCount: Int = 10,
    searchPredicate: ((T, String) -> Boolean)? = null,
) {
    var query by remember { mutableStateOf("") }
    val showSearch = items.size >= searchMinItemCount
    val filtered = remember(items, query, searchPredicate) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            items
        } else {
            items.filter { item ->
                searchPredicate?.invoke(item, trimmed)
                    ?: (itemLabel(item).contains(trimmed, ignoreCase = true) ||
                        itemSubtitle?.invoke(item)?.contains(trimmed, ignoreCase = true) == true)
            }
        }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
        imePadding = showSearch,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.84f)
                .padding(horizontal = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSheetHeader(title = title, subtitle = subtitle)
            if (showSearch) {
                DsCompactSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = searchPlaceholder,
                    clearDescription = clearSearchDescription,
                    onRequestFocus = {},
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (filtered.isEmpty()) {
                DsEmptyState(
                    icon = Icons.Rounded.Search,
                    title = emptyTitle,
                    kind = DsEmptyStateKind.SEARCH,
                    modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xl),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    items(
                        items = filtered,
                        key = if (itemKey != null) { item -> itemKey(item) } else null,
                    ) { item ->
                        DsChoiceRow(
                            title = itemLabel(item),
                            subtitle = itemSubtitle?.invoke(item),
                            badge = itemBadge?.invoke(item),
                            icon = itemIcon?.invoke(item),
                            selected = item == selectedItem,
                            onClick = {
                                onSelect(item)
                                onDismiss()
                            },
                        )
                    }
                    item { Spacer(Modifier.height(AgclioDesign.spacing.md)) }
                }
            }
        }
    }
}
