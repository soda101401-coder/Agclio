package com.agclio.ui.designsystem

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.dsCollapseRebound
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.defaultMinSize

/**
 * FlClash-aligned inline single-choice settings row (`ListItem.options` equivalent).
 *
 * Keeps settings rows flat and single-line by default (omit [subtitle] unless surfacing a live
 * value mismatch), renders the current selection on the trailing edge, and opens an anchored
 * popup menu with drag-carry and checkmark feedback for 2..5 short options.
 */
@Composable
fun <T> DsOptionRow(
    title: String,
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    selectedLabel: String? = null,
    optionLeading: (@Composable (T) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    var pendingSelection by remember { mutableStateOf<(() -> Unit)?>(null) }
    val currentOnSelect by rememberUpdatedState(onSelect)
    val carryState = rememberDsPopupCarryState()
    val trigger = rememberDsPopupTriggerState()
    val canOpen = enabled && options.isNotEmpty() && pendingSelection == null
    val resolvedValue = selectedLabel ?: options.firstOrNull { it.value == selected }?.label.orEmpty()
    val scheme = MaterialTheme.colorScheme
    val titleColor = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
    val valueColor = if (enabled) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)

    Box(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(if (expanded) dsPressHighlightFill() else Color.Transparent)
                .dsPopupAnchorCarry(
                    state = carryState,
                    enabled = canOpen,
                    openImmediately = true,
                    onOpen = { if (canOpen) expanded = true },
                )
                .clickable(enabled = canOpen, role = Role.Button) { expanded = true }
                .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier.defaultMinSize(minWidth = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = valueColor,
                        modifier = Modifier.size(AgclioDesign.iconSizes.md),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = titleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = valueColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.widthIn(max = 176.dp).then(
                    if (com.agclio.theme.isJellyPopupMotionEnabled()) Modifier.dsCollapseRebound(
                        expanded = expanded, trigger = trigger, kind = DsPopupSourceKind.BARE,
                    ) else Modifier,
                ),
            ) {
                if (optionLeading != null) {
                    optionLeading(selected)
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = resolvedValue,
                    color = valueColor,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(AgclioDesign.spacing.xxs))
                Icon(
                    imageVector = DsRoundedIcons.Down,
                    contentDescription = null,
                    tint = valueColor,
                    modifier = if (com.agclio.theme.isJellyPopupMotionEnabled()) Modifier else
                        Modifier.dsCollapseRebound(expanded = expanded, trigger = trigger),
                )
            }
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            fitContent = true,
            carryState = carryState,
            trigger = trigger,
            onClosed = {
                val action = pendingSelection
                pendingSelection = null
                action?.invoke()
            },
        ) {
            Column(Modifier.selectableGroup()) {
                options.forEach { option ->
                    DsActionItem(
                        text = { Text(option.label) },
                        leadingIcon = optionLeading?.let { leading -> { leading(option.value) } },
                        selected = option.value == selected,
                        enabled = option.enabled,
                        onClick = {
                            if (expanded && pendingSelection == null) {
                                pendingSelection = { currentOnSelect(option.value) }
                                expanded = false
                            }
                        },
                    )
                }
            }
        }
    }
}
