package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.zIndex

/** Single floating action: the same 40dp shell and 48dp hit target on either side of DsTopBar. */
@Composable
fun DsTopBarIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(AgclioDesign.sizes.touchTarget)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                enabled = enabled,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        val tactileEnabled = enabled && !dsMaterialHandlesOwnPress() && !AgclioDesign.reducedMotion
        val tactile = rememberDsTactileState(DsTactilePreset.CAPSULE)
        Box(
            modifier = Modifier
                .size(AgclioDesign.sizes.primaryPillHeight)
                .zIndex(if (tactileEnabled && tactile.isActive) 1f else 0f)
                .dsTactilePointer(tactile, enabled = tactileEnabled),
            contentAlignment = Alignment.Center,
        ) {
            DsTopBarCapsuleSurface(
                color = dsMaterialCardColor(dsGroupedCardColor()),
                border = dsFloatingControlBorder(),
                backdropBase = dsGroupedCardColor(),
                modifier = Modifier
                    .matchParentSize()
                    .dsTactileShell(tactile, CircleShape, enabled = tactileEnabled)
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .dsTactileContent(tactile, enabled = tactileEnabled),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon,
                    contentDescription = contentDescription,
                    tint = if (enabled) dsReadableForeground(dsGroupedCardColor(), contentColor, 3f)
                        else contentColor.copy(alpha = minOf(contentColor.alpha, AgclioDesign.alpha.disabled)),
                    modifier = Modifier.size(AgclioDesign.iconSizes.md)
                )
            }
        }
    }
}
