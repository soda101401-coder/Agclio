package ai.antigem.ui.files

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Composable
internal fun FileExplorerBreadcrumbs(
    crumbs: List<Crumb>,
    currentPath: String,
    onSelectPath: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (crumbs.isEmpty()) return

    val colors = MaterialTheme.colorScheme
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val touchTarget = AgclioDesign.sizes.touchTarget
    val indication = LocalIndication.current
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = crumbs.lastIndex)

    LaunchedEffect(currentPath, crumbs.size) {
        if (crumbs.isNotEmpty()) {
            listState.scrollToItem(crumbs.lastIndex)
        }
    }

    LazyRow(
        state = listState,
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(
            items = crumbs,
            key = { index, crumb -> "${crumb.path}#$index" },
        ) { index, crumb ->
            val isCurrent = index == crumbs.lastIndex
            val contentColor = if (isCurrent) colors.onPrimaryContainer else colors.onSurfaceVariant

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (index > 0) {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(AgclioDesign.iconSizes.sm)
                            .graphicsLayer { scaleX = if (isRtl) -1f else 1f },
                    )
                }

                val chipModifier = Modifier
                    .heightIn(min = touchTarget)
                    .widthIn(min = touchTarget, max = 160.dp)
                    .clip(CircleShape)
                    .then(
                        if (isCurrent) {
                            Modifier
                                .background(colors.primaryContainer)
                                .semantics {
                                    heading()
                                    selected = true
                                }
                        } else {
                            Modifier.clickable(
                                interactionSource = null,
                                indication = indication,
                                role = Role.Button,
                                onClick = { onSelectPath(crumb.path) },
                            )
                        },
                    )
                    .padding(horizontal = AgclioDesign.spacing.sm)

                Row(
                    modifier = chipModifier,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    crumb.icon?.let { icon ->
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                        )
                    }
                    Text(
                        text = crumb.label,
                        style = AgclioDesign.typography.rowTitle,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
