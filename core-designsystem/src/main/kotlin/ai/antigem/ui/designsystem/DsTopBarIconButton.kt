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
) {
    val navInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(AgclioDesign.sizes.touchTarget)
            .clickable(
                interactionSource = navInteraction,
                indication = null,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        val navTactileEnabled = !dsMaterialHasBackdrop() && !AgclioDesign.reducedMotion
        val navTactile = rememberDsTactileState(DsTactilePreset.CAPSULE)
        Box(
            modifier = Modifier
                .size(AgclioDesign.sizes.primaryPillHeight)
                .zIndex(if (navTactileEnabled && navTactile.isActive) 1f else 0f)
                .dsTactilePointer(navTactile, enabled = navTactileEnabled),
            contentAlignment = Alignment.Center,
        ) {
            DsTopBarCapsuleSurface(
                color = dsMaterialCardColor(dsGroupedCardColor()),
                border = dsFloatingControlBorder(),
                backdropBase = dsGroupedCardColor(),
                modifier = Modifier
                    .matchParentSize()
                    .dsTactileShell(navTactile, CircleShape, enabled = navTactileEnabled)
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .dsTactileContent(navTactile, enabled = navTactileEnabled),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon,
                    contentDescription = contentDescription,
                    tint = dsReadableForeground(dsGroupedCardColor(), contentColor, 3f),
                    modifier = Modifier.size(AgclioDesign.iconSizes.md)
                )
            }
        }
    }
}
