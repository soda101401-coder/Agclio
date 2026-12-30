package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Canonical flat, zero-nesting action/selection row for [DsBottomSheet] lists.
 * Enforces single-layer sheet discipline (no nested cards), full-width hit target,
 * consistent 30dp icon tile, typography, trailing action cue, and inset divider alignment.
 */
@Composable
fun DsSheetActionRow(
    title: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null,
    trailingLabel: String? = null,
    trailingLabelColor: Color = MaterialTheme.colorScheme.primary,
    trailingLabelMuted: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    showChevron: Boolean = onClick != null,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val titleColor = if (destructive) scheme.error else scheme.onSurface
    val hasLeading = leading != null || icon != null
    val clickModifier = if (onClick != null) {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.listRow)
            .alpha(if (enabled) 1f else AgclioDesign.alpha.disabled)
            .then(clickModifier)
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasLeading) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .background(
                        if (destructive) scheme.error.copy(alpha = 0.10f)
                        else scheme.onSurface.copy(alpha = AgclioDesign.alpha.subtleBg),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    leading != null -> leading()
                    icon != null -> Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (destructive) scheme.error else scheme.onSurface,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = AgclioDesign.typography.rowTitle,
                fontWeight = FontWeight.Medium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (trailing != null) {
            trailing()
        } else if (!trailingLabel.isNullOrBlank()) {
            Text(
                text = trailingLabel,
                fontSize = 12.5.sp,
                fontWeight = if (trailingLabelMuted) FontWeight.Normal else FontWeight.SemiBold,
                color = if (trailingLabelMuted) scheme.onSurfaceVariant else trailingLabelColor,
                maxLines = 1,
            )
        }

        if (showChevron) {
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** Canonical divider between [DsSheetActionRow] items inside a [DsBottomSheet]. */
@Composable
fun DsSheetDivider(
    modifier: Modifier = Modifier,
    hasLeadingIcon: Boolean = true,
) {
    DsInsetDivider(
        modifier = modifier,
        startIndent = if (hasLeadingIcon) 58.dp else AgclioDesign.spacing.screenHorizontal,
        endIndent = AgclioDesign.spacing.screenHorizontal,
    )
}

/**
 * Canonical single-layer grouped card fill inside a canvas-toned [DsBottomSheet] /
 * [DsSnapBottomSheet]. Because [DsSnapBottomSheet] runs inside an idempotent
 * [com.agclio.theme.DsElevatedSurfaceTheme] with [com.agclio.theme.LocalSurfaceLevel] reset to
 * [com.agclio.theme.DsSurfaceLevel.Page], delegating to [dsGroupedCardColor] automatically yields
 * crisp white in light mode and elevated card tone in dark mode without double-lifting.
 */
@Composable
fun dsSheetCardColor(): Color = dsGroupedCardColor()

/**
 * Single-layer grouped card for [DsBottomSheet] / [DsSnapBottomSheet] canvas hosts.
 * Provides FlClash / iOS grouped-sheet contrast against [dsSheetContainerColor] with continuous
 * card-group corners, zero border, and aligned [DsInsetDivider] separators.
 */
@Composable
fun DsSheetCardGroup(
    count: Int,
    modifier: Modifier = Modifier,
    dividerStartIndent: Dp = 16.dp,
    itemKey: (Int) -> Any = { it },
    item: @Composable (Int) -> Unit,
) {
    DsSettingsGroup(
        count = count,
        modifier = modifier,
        containerColor = dsSheetCardColor(),
        dividerStartIndent = dividerStartIndent,
        itemKey = itemKey,
        item = item,
    )
}

/**
 * Canonical explanatory footer note aligned to [AgclioDesign.spacing.screenHorizontal] inside
 * a [DsBottomSheet], avoiding double horizontal padding with [DsSectionFooter].
 */
@Composable
fun DsSheetFooterNote(
    text: String,
    modifier: Modifier = Modifier,
) {
    DsSectionFooter(
        text = text,
        modifier = modifier
            .padding(horizontal = AgclioDesign.spacing.xs)
            .padding(top = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.lg),
    )
}
