package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal const val ComposerCollapsedCapsuleThreshold = 0.04f

@Composable
internal fun ChatInputCollapsedCapsule(
    composerCollapseProgress: Float,
    isDark: Boolean,
    isStreaming: Boolean,
    isBackgroundActive: Boolean,
    collapsedStatusPhase: AgentRunPhase?,
    collapsedStatusMeta: String?,
    onExpandComposer: (() -> Unit)?,
    onStopStreaming: () -> Unit,
) {
    if (composerCollapseProgress > ComposerCollapsedCapsuleThreshold) {
        val pillAlpha = ((composerCollapseProgress - 0.14f) / 0.86f).coerceIn(0f, 1f)
        val pillGlass = ai.antigem.ui.designsystem.dsMaterialHasBackdrop()
        val pillBase = ai.antigem.ui.designsystem.dsGroupedCardColor()
        val pillRunning = isStreaming || isBackgroundActive
        val pillColor = if (pillGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(pillBase)
        val activePhase = collapsedStatusPhase?.takeIf { pillRunning && it.isActive }
        val pillAttention = activePhase?.needsAttention == true ||
            activePhase == AgentRunPhase.RETRYING || activePhase == AgentRunPhase.RECONNECTING
        val showStop = pillRunning && !pillAttention
        val pillBorder = if (pillAttention) {
            BorderStroke(0.8.dp, ai.antigem.theme.AppColors.warning.copy(alpha = if (isDark) 0.42f else 0.36f))
        } else {
            ai.antigem.ui.designsystem.dsFloatingControlBorder()
        }
        val pillSurfaceModifier = Modifier
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
            .then(
                if (pillGlass) Modifier.dsMaterialBackdrop(CircleShape, pillBase, pressedScale = 1.04f)
                else Modifier.dsSubtleSpecularHighlight(CircleShape, enabled = true)
            )
            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING)
        val labelRes = when {
            activePhase != null -> activePhase.compactLabelResource()
            pillRunning -> R.string.composer_scroll_pill_running
            else -> R.string.composer_scroll_pill_reply
        }
        val labelColor = if (pillAttention) ai.antigem.theme.AppColors.warning else MaterialTheme.colorScheme.onSurface
        val stopDescription = stringResource(R.string.chat_input_bar_stop)

        Row(
            modifier = Modifier
                .padding(bottom = 6.dp)
                .graphicsLayer {
                    alpha = pillAlpha
                    translationY = (1f - composerCollapseProgress) * 18.dp.toPx()
                    val s = 0.92f + 0.08f * composerCollapseProgress
                    scaleX = s
                    scaleY = s
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = { onExpandComposer?.invoke() },
                shape = CircleShape,
                color = pillColor,
                border = pillBorder,
                shadowElevation = 0.dp,
                modifier = if (showStop) Modifier.weight(1f, fill = false).then(pillSurfaceModifier)
                    else pillSurfaceModifier
            ) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 42.dp)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = if (pillRunning) workingPhaseIcon(activePhase) else DsRoundedIcons.Edit,
                        contentDescription = null,
                        tint = if (pillAttention) labelColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (pillAttention) FontWeight.SemiBold else FontWeight.Medium,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.agentLabelShimmer(
                            active = pillRunning && !pillAttention,
                            color = labelColor
                        )
                    )
                    if (!collapsedStatusMeta.isNullOrBlank()) {
                        Text(
                            text = "·",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                            maxLines = 1
                        )
                        Text(
                            text = collapsedStatusMeta,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (pillAttention) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowDown,
                            contentDescription = null,
                            tint = labelColor,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
            if (showStop) {
                Surface(
                    onClick = onStopStreaming,
                    shape = CircleShape,
                    color = pillColor,
                    border = ai.antigem.ui.designsystem.dsFloatingControlBorder(),
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .size(42.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = stopDescription
                        }
                        .then(pillSurfaceModifier)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(2.5.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f))
                        )
                    }
                }
            }
        }
    }
}

internal fun Modifier.composerUpperRowCollapse(progress: () -> Float): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val p = progress().coerceIn(0f, 1f)
    val h = (placeable.height * (1f - p)).toInt().coerceAtLeast(0)
    layout(placeable.width, h) {
        if (p < 0.99f) {
            placeable.placeRelativeWithLayer(0, 0) {
                alpha = (1f - p * 1.4f).coerceIn(0f, 1f)
                translationY = p * 10.dp.toPx()
            }
        }
    }
}

internal fun Modifier.composerLowerHeightCollapse(
    progress: () -> Float,
    collapsedHeightDp: Dp,
): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val p = progress().coerceIn(0f, 1f)
    val targetH = collapsedHeightDp.roundToPx().coerceAtMost(placeable.height)
    val h = (placeable.height + ((targetH - placeable.height) * p)).toInt().coerceAtLeast(targetH)
    layout(placeable.width, h) {
        if (p < 0.99f) {
            placeable.placeRelative(0, 0)
        }
    }
}
