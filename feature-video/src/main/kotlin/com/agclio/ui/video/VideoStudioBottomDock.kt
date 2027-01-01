package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsEdge
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsEdgeMaterial
import com.agclio.ui.designsystem.dsOpacityPressFeedback

@Composable
internal fun VideoStudioBottomDock(
    onOpenAiEdit: () -> Unit,
    onOpenAspect: () -> Unit,
    onOpenPackaging: () -> Unit,
    onOpenPacing: () -> Unit,
    onOpenAssets: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .dsEdgeMaterial(
                base = MaterialTheme.colorScheme.background,
                edge = DsEdge.Bottom,
                solidFraction = 0.64f,
            )
            .navigationBarsPadding()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DockActionItem(
            icon = DsRoundedIcons.Reasoning,
            label = stringResource(R.string.video_dock_ai_edit),
            onClick = onOpenAiEdit,
            highlighted = true,
            modifier = Modifier.weight(1f),
        )
        DockActionItem(
            icon = DsRoundedIcons.Image,
            label = stringResource(R.string.video_dock_framing),
            onClick = onOpenAspect,
            modifier = Modifier.weight(1f),
        )
        DockActionItem(
            icon = DsRoundedIcons.Palette,
            label = stringResource(R.string.video_dock_packaging),
            onClick = onOpenPackaging,
            modifier = Modifier.weight(1f),
        )
        DockActionItem(
            icon = DsRoundedIcons.Appearance,
            label = stringResource(R.string.video_dock_pacing),
            onClick = onOpenPacing,
            modifier = Modifier.weight(1f),
        )
        DockActionItem(
            icon = DsRoundedIcons.FolderOpen,
            label = stringResource(R.string.video_dock_assets),
            onClick = onOpenAssets,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DockActionItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val tint = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .heightIn(min = AgclioDesign.sizes.touchTarget)
            .dsOpacityPressFeedback()
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(DsRoundedIcons.toolbarSize),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal,
            color = tint,
            maxLines = 1,
        )
    }
}
