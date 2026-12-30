package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.LocalReducedMotion
import com.agclio.theme.rememberDsPopupTriggerState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

private val CategoryControlHeight = 36.dp
private val CategoryChipHorizontalPadding = 16.dp
private val CategoryChipSpacing = 8.dp
private val CategoryOverflowFadeWidth = 24.dp
private val CategoryOverflowMenuMaxHeight = 316.dp

/** Visual container style for [DsFilterPickerButton]. */
enum class DsFilterPickerStyle {
    /** Standard 36dp borderless neutral full-pill picker (FlClash `_PickerButton` equivalent). */
    PILL,
    /** Bare text + chevron trigger for dense inline tab rows. */
    BARE,
}

/**
 * Standard 36dp horizontal category strip (FlClash `GroupTabs` equivalent).
 *
 * Renders borderless neutral full-pill chips with solid `primary` reserved exclusively for the
 * selected item. When items overflow the viewport width, a 24dp trailing edge fade and a 36dp
 * circular overflow menu button automatically appear, opening a 7.5-row-capped [DsAnchoredPopup].
 */
@Composable
fun <T> DsCategoryStrip(
    items: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 0.dp,
    fadeColor: Color = dsCurrentSurfaceColor(),
    showOverflowMenu: Boolean = true,
    overflowContentDescription: String? = null,
    enabled: Boolean = true,
) {
    if (items.isEmpty()) return
    val listState = rememberLazyListState()
    val hasOverflow by remember(listState) {
        derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
    }
    val showFade by remember(listState) {
        derivedStateOf { listState.canScrollForward }
    }
    val showMoreButton = showOverflowMenu && hasOverflow
    var overflowExpanded by remember { mutableStateOf(false) }
    val overflowTrigger = rememberDsPopupTriggerState()

    LaunchedEffect(selected, items) {
        val index = items.indexOfFirst { it.value == selected }
        if (index < 0) return@LaunchedEffect
        val info = listState.layoutInfo
        val itemInfo = info.visibleItemsInfo.firstOrNull { it.index == index }
        val fullyVisible = itemInfo != null &&
            itemInfo.offset >= info.viewportStartOffset &&
            (itemInfo.offset + itemInfo.size) <= info.viewportEndOffset
        if (!fullyVisible) {
            val targetOffset = -(info.viewportSize.width / 3).coerceAtLeast(0)
            listState.animateScrollToItem(index, targetOffset)
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = CategoryControlHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .drawWithContent {
                    drawContent()
                    if (showFade && size.width > 0f && size.height > 0f) {
                        val fadePx = CategoryOverflowFadeWidth.toPx().coerceAtMost(size.width)
                        val startX = size.width - fadePx
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(fadeColor.copy(alpha = 0f), fadeColor),
                                startX = startX,
                                endX = size.width,
                            ),
                            topLeft = Offset(startX, 0f),
                            size = Size(fadePx, size.height),
                        )
                    }
                },
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = if (showMoreButton) 4.dp else horizontalPadding,
            ),
            horizontalArrangement = Arrangement.spacedBy(CategoryChipSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(
                items = items,
                key = { idx, item -> item.value?.hashCode() ?: idx },
            ) { _, item ->
                DsCategoryChip(
                    label = item.label,
                    selected = item.value == selected,
                    onClick = { onSelect(item.value) },
                    enabled = enabled && item.enabled,
                    contentDescription = item.contentDescription,
                )
            }
        }

        if (showMoreButton) {
            Box(
                modifier = Modifier.padding(start = 8.dp, end = horizontalPadding),
                contentAlignment = Alignment.Center,
            ) {
                val tonalFill = dsTonalActionFill(
                    fadeColor,
                    MaterialTheme.colorScheme.onSurface,
                    lightweight = false,
                )
                val iconTint = MaterialTheme.colorScheme.onSurface
                Box(
                    modifier = Modifier
                        .size(CategoryControlHeight)
                        .clip(CircleShape)
                        .background(tonalFill)
                        .dsPopupMenuTrigger(
                            expanded = overflowExpanded,
                            trigger = overflowTrigger,
                            onOpen = { if (enabled) overflowExpanded = true },
                            enabled = enabled,
                            kind = DsPopupSourceKind.CONTROL,
                        )
                        .clickable(
                            enabled = enabled,
                            role = Role.DropdownList,
                            onClick = { overflowExpanded = !overflowExpanded },
                        )
                        .semantics {
                            if (overflowContentDescription != null) {
                                contentDescription = overflowContentDescription
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = null,
                        tint = if (enabled) iconTint else iconTint.copy(alpha = AgclioDesign.alpha.disabled),
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                    )
                }

                DsAnchoredPopup(
                    expanded = overflowExpanded,
                    trigger = overflowTrigger,
                    onDismissRequest = { overflowExpanded = false },
                    maxMenuWidth = 248.dp,
                    belowAnchor = true,
                ) {
                    Column(modifier = Modifier.heightIn(max = CategoryOverflowMenuMaxHeight)) {
                        items.forEach { item ->
                            val isSelected = item.value == selected
                            DsActionItem(
                                text = {
                                    Text(
                                        text = item.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                selected = isSelected,
                                enabled = item.enabled,
                                trailingIcon = if (isSelected) {
                                    {
                                        Icon(
                                            imageVector = DsRoundedIcons.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    overflowExpanded = false
                                    onSelect(item.value)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Single 36dp borderless category chip used by [DsCategoryStrip].
 *
 * Unselected uses the neutral grouped-card surface; selected uses solid `primary` fill.
 */
@Composable
fun DsCategoryChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val fill = if (selected) dsHighContrastFill() else dsGroupedCardColor()
    val baseContent = if (selected) {
        dsOnHighContrastFill()
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val content = if (enabled) baseContent else baseContent.copy(alpha = AgclioDesign.alpha.disabled)
    val chipShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val tactileEnabled = enabled && !LocalReducedMotion.current
    val tactileState = rememberDsTactileState(DsTactilePreset.BUTTON)

    Box(
        modifier = modifier
            .heightIn(min = CategoryControlHeight)
            .zIndex(if (tactileEnabled && tactileState.isActive) 1f else 0f)
            .dsTactilePointer(tactileState, enabled = tactileEnabled),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = chipShape,
            color = fill,
            contentColor = content,
            border = null,
            modifier = Modifier
                .matchParentSize()
                .dsTactileShell(tactileState, chipShape, enabled = tactileEnabled),
            content = {},
        )
        CompositionLocalProvider(LocalContentColor provides content) {
            Row(
                modifier = Modifier
                    .clip(chipShape)
                    .semantics {
                        this.selected = selected
                        if (contentDescription != null) {
                            this.contentDescription = contentDescription
                        }
                    }
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        enabled = enabled,
                        role = Role.Tab,
                        onClick = onClick,
                    )
                    .dsTactileContent(tactileState, enabled = tactileEnabled)
                    .padding(horizontal = CategoryChipHorizontalPadding, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    style = AgclioDesign.typography.rowSubtitle.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Standard 36dp filter / sort picker button with a flat options list (FlClash `_PickerButton` equivalent).
 *
 * Displays the current label, optional tabular [detail] count, and a trailing chevron, opening
 * a checkmarked [DsAnchoredPopup] on press.
 */
@Composable
fun <T> DsFilterPickerButton(
    label: String,
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    optionDetail: ((T) -> String?)? = null,
    highlightActive: Boolean = false,
    style: DsFilterPickerStyle = DsFilterPickerStyle.PILL,
    enabled: Boolean = true,
    maxMenuWidth: Dp = 248.dp,
) {
    var expanded by remember { mutableStateOf(false) }

    DsFilterPickerButton(
        label = label,
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier,
        detail = detail,
        highlightActive = highlightActive,
        style = style,
        enabled = enabled && options.isNotEmpty(),
        maxMenuWidth = maxMenuWidth,
    ) {
        Column(modifier = Modifier.heightIn(max = CategoryOverflowMenuMaxHeight)) {
            options.forEach { option ->
                val isSelected = option.value == selected
                val rowDetail = optionDetail?.invoke(option.value)
                DsActionItem(
                    text = {
                        Text(
                            text = option.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    selected = isSelected,
                    enabled = option.enabled,
                    trailingIcon = if (rowDetail != null || isSelected) {
                        {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (rowDetail != null) {
                                    Text(
                                        text = rowDetail,
                                        style = AgclioDesign.typography.rowSubtitle.copy(
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                                    )
                                }
                            }
                        }
                    } else {
                        null
                    },
                    onClick = {
                        expanded = false
                        onSelect(option.value)
                    },
                )
            }
        }
    }
}

/**
 * Standard 36dp filter picker anchor accepting custom [menuContent] (such as nested multi-level
 * filter menus built with [DsNestedPopupContent]).
 */
@Composable
fun DsFilterPickerButton(
    label: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    highlightActive: Boolean = false,
    style: DsFilterPickerStyle = DsFilterPickerStyle.PILL,
    enabled: Boolean = true,
    maxMenuWidth: Dp = 248.dp,
    menuContent: @Composable ColumnScope.() -> Unit,
) {
    val popupTrigger = rememberDsPopupTriggerState()
    val scheme = MaterialTheme.colorScheme
    val isBare = style == DsFilterPickerStyle.BARE
    val shape = if (isBare) RoundedCornerShape(10.dp) else RoundedCornerShape(AgclioDesign.radii.pill)
    val baseLabelColor = when {
        isBare && (highlightActive || expanded) -> scheme.primary
        isBare -> scheme.onSurfaceVariant
        else -> scheme.onSurface
    }
    val baseIconColor = if (isBare && (highlightActive || expanded)) scheme.primary else scheme.onSurfaceVariant
    val labelColor = if (enabled) baseLabelColor else baseLabelColor.copy(alpha = AgclioDesign.alpha.disabled)
    val iconColor = if (enabled) baseIconColor else baseIconColor.copy(alpha = AgclioDesign.alpha.disabled)
    val detailColor = if (enabled) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .heightIn(min = CategoryControlHeight)
                .clip(shape)
                .background(if (isBare) Color.Transparent else dsGroupedCardColor())
                .dsPopupMenuTrigger(
                    expanded = expanded,
                    trigger = popupTrigger,
                    onOpen = { if (enabled) onExpandedChange(true) },
                    enabled = enabled,
                    kind = if (isBare) DsPopupSourceKind.BARE else DsPopupSourceKind.CONTROL,
                )
                .clickable(
                    enabled = enabled,
                    role = Role.DropdownList,
                    onClick = { onExpandedChange(!expanded) },
                )
                .padding(
                    start = if (isBare) 8.dp else 14.dp,
                    end = if (isBare) 8.dp else 10.dp,
                    top = 6.dp,
                    bottom = 6.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isBare) 3.dp else 6.dp),
        ) {
            if (!isBare && highlightActive) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(scheme.primary),
                )
            }
            Text(
                text = label,
                style = AgclioDesign.typography.rowSubtitle.copy(
                    fontWeight = if (highlightActive) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = AgclioDesign.typography.rowSubtitle.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    color = detailColor,
                    maxLines = 1,
                )
            }
            Icon(
                imageVector = DsRoundedIcons.Down,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(15.dp),
            )
        }

        DsAnchoredPopup(
            expanded = expanded,
            trigger = popupTrigger,
            onDismissRequest = { onExpandedChange(false) },
            maxMenuWidth = maxMenuWidth,
            belowAnchor = true,
            content = menuContent,
        )
    }
}
