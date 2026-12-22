package ai.antigem.ui.files

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsFloatingControlBorder
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsMaterialCardColor
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun FileExplorerPathPill(
    folderName: String,
    crumbs: List<Crumb>,
    currentPath: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelectPath: (String) -> Unit,
    onCopyPath: () -> Unit,
    onOpenPlaces: () -> Unit,
    modifier: Modifier = Modifier,
    fillMaxWidth: Boolean = false,
) {
    val reduced = AgclioDesign.reducedMotion
    val colors = MaterialTheme.colorScheme
    val buttonFill = dsMaterialCardColor(dsGroupedCardColor())
    val buttonBorder = dsFloatingControlBorder()
    val interaction = remember { MutableInteractionSource() }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = AppMotion.Springs.disclosureFloat(reduced),
        label = "file_explorer_path_chevron",
    )
    val reversedCrumbs = remember(crumbs) { crumbs.asReversed() }
    val triggerDescription = stringResource(R.string.explorer_components_places)
    val togglePathMenu = { onExpandedChange(!expanded) }
    val trigger = rememberDsPopupTriggerState()

    Box(
        modifier = modifier,
        contentAlignment = if (fillMaxWidth) Alignment.CenterStart else Alignment.Center,
    ) {
        DsTopBarCapsuleSurface(
            color = buttonFill,
            border = buttonBorder,
            backdropBase = dsGroupedCardColor(),
            modifier = Modifier
                .then(if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier)
                .heightIn(min = 40.dp)
                .dsCollapseRebound(expanded = expanded, trigger = trigger),
        ) {
            Box(
                modifier = Modifier
                    .then(if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier)
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = togglePathMenu,
                    )
                    .semantics {
                        heading()
                        contentDescription = "$folderName, $triggerDescription"
                    }
                    .padding(horizontal = AgclioDesign.spacing.md),
                contentAlignment = if (fillMaxWidth) Alignment.CenterStart else Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = folderName,
                        style = AgclioDesign.typography.pageTitle,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(16.dp)
                            .graphicsLayer { rotationZ = chevronRotation },
                    )
                }
            }
        }

        DsAnchoredPopup(
            expanded = expanded,
            trigger = trigger,
            onDismissRequest = { onExpandedChange(false) },
            maxMenuWidth = 280.dp,
            fitContent = false,
            scrollContent = true,
            belowAnchor = true,
        ) {
            reversedCrumbs.forEachIndexed { index, crumb ->
                val isCurrent = index == 0
                val isLast = index == reversedCrumbs.lastIndex
                DsActionItem(
                    text = {
                        Text(
                            text = crumb.label,
                            style = AgclioDesign.typography.rowTitle,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isCurrent) colors.primary else colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        PathRailNode(
                            isFirst = isCurrent,
                            isLast = isLast,
                            isCurrent = isCurrent,
                        )
                    },
                    leadingIconSize = 36.dp,
                    selected = isCurrent,
                    onClick = {
                        onExpandedChange(false)
                        if (!isCurrent && crumb.path != currentPath) {
                            onSelectPath(crumb.path)
                        }
                    },
                )
            }
            if (reversedCrumbs.isNotEmpty()) {
                DsHairlineDivider()
            }
            DsActionItem(
                text = {
                    Text(
                        text = stringResource(R.string.file_explorer_copy_folder_path),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = { Icon(DsRoundedIcons.Copy, null) },
                onClick = {
                    onExpandedChange(false)
                    onCopyPath()
                },
            )
            DsActionItem(
                text = {
                    Text(
                        text = stringResource(R.string.explorer_components_places),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = { Icon(DsRoundedIcons.SdCard, null) },
                trailingIcon = {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                        tint = colors.onSurfaceVariant,
                    )
                },
                onClick = {
                    onExpandedChange(false)
                    onOpenPlaces()
                },
            )
        }
    }
}

@Composable
private fun PathRailNode(
    isFirst: Boolean,
    isLast: Boolean,
    isCurrent: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val railColor = colors.outlineVariant.copy(alpha = 0.65f)
    Box(
        modifier = Modifier.size(width = 20.dp, height = 36.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (!isFirst) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .width(1.5.dp)
                    .height(14.dp)
                    .background(railColor),
            )
        }
        if (!isLast) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .width(1.5.dp)
                    .height(14.dp)
                    .background(railColor),
            )
        }
        Box(
            modifier = Modifier
                .size(if (isCurrent) 9.dp else 7.dp)
                .clip(CircleShape)
                .background(if (isCurrent) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.5f)),
        )
    }
}
