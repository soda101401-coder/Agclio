package ai.antigem.ui.designsystem

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DsConnectionNotice(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    detailActionLabel: String? = null,
    onDetailAction: (() -> Unit)? = null
) {
    val reason = detail?.trim()?.takeIf { it.isNotEmpty() }
    var detailExpanded by remember(title, reason) { mutableStateOf(false) }
    val disclosureRotation = AppMotion.disclosureRotation(detailExpanded)
    val colors = MaterialTheme.colorScheme
    val fill = dsGroupedCardColor()
    val foreground = dsReadableForeground(fill, colors.onSurface)
    val muted = dsReadableForeground(fill, colors.onSurfaceVariant)
    val hasExpandedCard = detailExpanded && reason != null
    val shape = if (hasExpandedCard) RoundedCornerShape(AgclioDesign.radii.cardGroup) else RoundedCornerShape(AgclioDesign.radii.lg)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .dsSurfaceInnerRim(
                shape = shape,
                tier = DsSurfaceRimTier.TACTILE,
                enabled = fill.alpha > 0.01f,
            ),
        shape = shape,
        color = fill,
        contentColor = foreground,
        border = null,
        tonalElevation = AgclioDesign.elevation.flat
    ) {
        Column(Modifier.fillMaxWidth()) {
            DisableSelection {
                BoxWithConstraints {
                    val stackActions = maxWidth - AgclioDesign.spacing.md * 2 < 240.dp ||
                        androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
                    val headerModifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (reason != null) {
                                Modifier
                                    .clip(shape)
                                    .clickable { detailExpanded = !detailExpanded }
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
                    val header: @Composable RowScope.() -> Unit = {
                        Icon(
                            DsRoundedIcons.Disconnected,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize),
                            tint = dsStatusContentColor(DsStatusTone.DANGER)
                        )
                        Text(
                            title,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                            color = foreground,
                            maxLines = if (stackActions) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (reason != null) {
                            val toggleInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .dsOpacityPressFeedback(enabled = true)
                                    .clip(CircleShape)
                                    .clickable(
                                        interactionSource = toggleInteraction,
                                        indication = null,
                                        onClick = { detailExpanded = !detailExpanded }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Right,
                                    contentDescription = stringResource(if (detailExpanded) R.string.notice_collapse_details else R.string.notice_expand_details),
                                    tint = muted,
                                    modifier = Modifier
                                        .size(DsRoundedIcons.popoverSize)
                                        .graphicsLayer { rotationZ = disclosureRotation.value }
                                )
                            }
                        }
                    }
                    val actions: @Composable () -> Unit = {
                        if (detailActionLabel != null && onDetailAction != null) {
                            DsButton(
                                text = detailActionLabel,
                                onClick = onDetailAction,
                                kind = DsButtonKind.TEXT,
                                minHeight = 36.dp
                            )
                        }
                        DsButton(text = actionLabel, onClick = onAction, minHeight = 36.dp)
                    }
                    if (stackActions) {
                        Column {
                            Row(
                                headerModifier,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                content = header,
                            )
                            FlowRow(
                                Modifier.fillMaxWidth().padding(
                                    start = AgclioDesign.spacing.md,
                                    end = AgclioDesign.spacing.md,
                                    bottom = AgclioDesign.spacing.xs,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs, Alignment.End),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            ) { actions() }
                        }
                    } else {
                        Row(
                            headerModifier,
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            header()
                            actions()
                        }
                    }
                }
            }
            if (reason != null) {
                DsExpandableContent(expanded = detailExpanded) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = AgclioDesign.spacing.md,
                                end = AgclioDesign.spacing.md,
                                bottom = AgclioDesign.spacing.sm
                            ),
                        shape = RoundedCornerShape(AgclioDesign.radii.md),
                        color = dsGroupedCanvasColor(),
                        tonalElevation = AgclioDesign.elevation.flat
                    ) {
                        SelectionContainer {
                            Text(
                                reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 112.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                            )
                        }
                    }
                }
            }
        }
    }
}

