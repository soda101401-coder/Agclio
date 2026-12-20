// Copyright 2026, compose-miuix-ui contributors
// SPDX-License-Identifier: Apache-2.0
// Adapted from Miuix v0.9.4 BreadcrumbBar: use Agclio's crumbs, theme and end-anchored scrolling.

package ai.antigem.ui.files

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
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
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val touchTarget = AgclioDesign.sizes.touchTarget
    val indication = LocalIndication.current
    BoxWithConstraints(modifier) {
        val itemMaxWidth = minOf(160.dp, maxWidth)
        // The selected directory is always last here. Native scrolling at the logical end
        // reveals it at first layout while still allowing the user to scroll to any ancestor.
        key(currentPath) {
            val scrollState = rememberScrollState()
            Row(
                modifier = Modifier.horizontalScroll(scrollState, reverseScrolling = true),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                crumbs.forEachIndexed { index, crumb ->
                    if (index > 0) {
                        Icon(
                            imageVector = DsRoundedIcons.Right,
                            contentDescription = null,
                            modifier = Modifier.size(AgclioDesign.iconSizes.sm).graphicsLayer {
                                scaleX = if (rtl) -1f else 1f
                            },
                            tint = colors.onSurfaceVariant,
                        )
                    }
                    val isCurrent = index == crumbs.lastIndex
                    val foreground = if (isCurrent) colors.onPrimaryContainer else colors.onSurfaceVariant
                    Row(
                        modifier = Modifier
                            .heightIn(min = touchTarget)
                            .widthIn(min = minOf(touchTarget, itemMaxWidth), max = itemMaxWidth)
                            .clip(CircleShape)
                            .then(
                                if (isCurrent) {
                                    Modifier.background(colors.primaryContainer).semantics {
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
                            .padding(horizontal = AgclioDesign.spacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        crumb.icon?.let { icon ->
                            Icon(icon, contentDescription = null, tint = foreground, modifier = Modifier.size(AgclioDesign.iconSizes.sm))
                        }
                        Text(
                            text = crumb.label,
                            style = AgclioDesign.typography.rowTitle,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            color = foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
