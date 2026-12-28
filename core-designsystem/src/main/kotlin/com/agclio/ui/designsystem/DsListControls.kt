package com.agclio.ui.designsystem

import androidx.compose.ui.graphics.Shape
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.AppMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Object management row for files, conversations, workspaces and agents.
 * The host owns identity, grouping, selection and menu state. Leading content may be a brand
 * mark, file-type icon or thumbnail. A trailing menu is replaced by selection in selection mode.
 */
@Composable
fun DsObjectRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onSelectedChange: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    subtitleMaxLines: Int = 1,
) {
    DsListRowLayout(title, onClick, modifier, subtitle, leading, trailing, onLongClick,
        selectionMode, selected, onSelectedChange, enabled, compact = false, subtitleMaxLines = subtitleMaxLines)
}

/** Compact rows preserve a 48dp touch target; [inputEnabled] gates input without changing tint. */
@Composable
fun DsCompactRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    titleColor: Color? = null,
    inputEnabled: Boolean = true,
    titleHighlightRanges: List<IntRange> = emptyList(),
) {
    DsListRowLayout(title, onClick, modifier, subtitle, leading, trailing, onLongClick,
        false, selected, null, enabled, compact = true, titleColor = titleColor, inputEnabled = inputEnabled,
        titleHighlightRanges = titleHighlightRanges)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DsListRowLayout(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier,
    subtitle: String?,
    leading: (@Composable () -> Unit)?,
    trailing: (@Composable () -> Unit)?,
    onLongClick: (() -> Unit)?,
    selectionMode: Boolean,
    selected: Boolean,
    onSelectedChange: ((Boolean) -> Unit)?,
    enabled: Boolean,
    compact: Boolean,
    titleColor: Color? = null,
    inputEnabled: Boolean = true,
    subtitleMaxLines: Int = 1,
    titleHighlightRanges: List<IntRange> = emptyList(),
) {
    val design = AgclioDesign.spacing
    val colors = MaterialTheme.colorScheme
    val rowColor = dsAnimatedSelectionFill(selected).value
    val interactive = enabled && inputEnabled
    val interaction = if (selectionMode) {
        Modifier.toggleable(
            value = selected, enabled = interactive && onSelectedChange != null,
            role = Role.Checkbox, onValueChange = { onSelectedChange?.invoke(it) }
        )
    } else {
        Modifier.combinedClickable(
            enabled = interactive, onClick = onClick,
            onLongClick = onLongClick
        )
    }
    Row(
        modifier = modifier.fillMaxWidth().background(rowColor).then(interaction)
            .heightIn(min = if (compact) AgclioDesign.sizes.touchTarget else AgclioDesign.sizes.listRow)
            .padding(horizontal = if (compact) design.sm else design.lg, vertical = design.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) design.sm else design.md)
    ) {
        if (leading != null) {
            val iconSize = if (compact) AgclioDesign.iconSizes.lg else AgclioDesign.sizes.topBarCircleButton
            Box(
                Modifier.size(iconSize).then(
                    if (compact) Modifier else Modifier.clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .background(dsGroupedCanvasColor())
                ),
                contentAlignment = Alignment.Center
            ) { leading() }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(design.xxs)) {
            val resolvedTitleColor = (titleColor ?: colors.onSurface).copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
            val resolvedTitleStyle = if (compact) MaterialTheme.typography.bodyMedium else AgclioDesign.typography.rowTitle
            if (titleHighlightRanges.isEmpty()) {
                Text(title, style = resolvedTitleStyle, color = resolvedTitleColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val highlightColor = colors.primary.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
                val annotated = buildAnnotatedString {
                    append(title)
                    for (range in titleHighlightRanges) {
                        val start = range.first.coerceIn(0, title.length)
                        val end = (range.last + 1).coerceIn(start, title.length)
                        if (end > start) {
                            addStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.SemiBold), start, end)
                        }
                    }
                }
                Text(annotated, style = resolvedTitleStyle, color = resolvedTitleColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = AgclioDesign.typography.rowSubtitle,
                    color = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled),
                    maxLines = subtitleMaxLines, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selectionMode) DsCheckbox(selected, onCheckedChange = null, enabled = enabled && onSelectedChange != null)
        else trailing?.invoke()
    }
}

/**
 * Lazy list hosts use stable item keys and this placement modifier for insertion, removal and
 * reorder settling. Appearance-only mode preserves streaming feed layout and avoids
 * a departing working row overlapping its replacement. Business gestures stay in the host.
 */
@Composable
fun LazyItemScope.dsObjectItemMotion(
    modifier: Modifier = Modifier,
    appearanceOnly: Boolean = false
): Modifier {
    val reduced = AgclioDesign.reducedMotion
    return modifier.animateItem(
        fadeInSpec = if (reduced) null else AppMotion.standardTween(AppMotion.Durations.FAST),
        placementSpec = if (reduced || appearanceOnly) null else AppMotion.Springs.snappy(),
        fadeOutSpec = if (reduced || appearanceOnly) null else AppMotion.standardTween(AppMotion.Durations.MICRO)
    )
}

data class DsSelectionAction(
    val icon: DsIconKind,
    val label: String,
    val onClick: () -> Unit,
    val destructive: Boolean = false,
    val enabled: Boolean = true
)

/** Floating selection action bar; place above the host's navigation/IME insets. */
@Composable
fun DsSelectionToolbar(
    visible: Boolean,
    actions: List<DsSelectionAction>,
    modifier: Modifier = Modifier
) {
    val reduced = AgclioDesign.reducedMotion
    AnimatedVisibility(
        visible = visible, modifier = modifier,
        enter = AppMotion.Transitions.selectionBarEnter(reduced),
        exit = AppMotion.Transitions.selectionBarExit(reduced)
    ) {
        val isDark = isAppInDarkTheme()
        val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
        val baseColor = dsGroupedCardColor()
        val glass = dsMaterialHasBackdrop()
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .dsFloatingSurfaceChrome(
                    shape = pillShape,
                    isDark = isDark,
                    backdropBase = baseColor,
                    pressedScale = 1.02f,
                ),
            shape = pillShape,
            color = if (glass) Color.Transparent else dsMaterialCardColor(baseColor),
            border = null,
            shadowElevation = AgclioDesign.elevation.flat
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                actions.forEach { action ->
                    val color = if (action.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        DsIconButton(icon = action.icon.vector, label = action.label,
                            onClick = action.onClick, tint = color,
                            iconSize = AgclioDesign.iconSizes.lg, enabled = action.enabled)
                        Text(action.label, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.semantics { hideFromAccessibility() },
                            color = color.copy(alpha = if (action.enabled) 1f else AgclioDesign.alpha.disabled),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** Unified key-value detail row for telemetry, account, and metadata cards. */
@Composable
fun DsKeyValueRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospaceValue: Boolean = false
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Text(
            text = label,
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = AgclioDesign.typography.rowSubtitle.copy(
                fontFamily = if (monospaceValue) FontFamily.Monospace else null
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

data class DsKeyValueItem(
    val label: String,
    val value: String,
    val monospace: Boolean = false
)

/** Unified static key-value summary card for account, status, diagnostics, and metadata rows. */
@Composable
fun DsKeyValueCard(
    rows: List<DsKeyValueItem>,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor()
) {
    if (rows.isEmpty()) return
    DsGroupedCard(modifier = modifier, containerColor = containerColor) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs)
        ) {
            rows.forEachIndexed { index, item ->
                if (index > 0) DsHairlineDivider()
                DsKeyValueRow(
                    label = item.label,
                    value = item.value,
                    monospaceValue = item.monospace
                )
            }
        }
    }
}

/** Unified inset block inside a static card (command, device code, rule preview, or readonly text). */
@Composable
fun DsInsetBlock(
    modifier: Modifier = Modifier,
    radius: Dp = AgclioDesign.radii.sm,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(radius))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = AgclioDesign.alpha.subtleBg)),
        content = content
    )
}

/**
 * Unified borderless grouped row container for LazyColumn lists.
 * Stacks seamlessly into a single whole card (shared continuous outer corners, square internal joins, inset dividers)
 * matching [DsSettingsGroup]. Callers should use 0dp vertical item spacing between adjacent rows.
 */
@Composable
fun DsGroupedListRow(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    showDivider: Boolean = index < count - 1,
    content: @Composable BoxScope.() -> Unit
) = DsGroupedListRow(
    shape = dsGroupedRowShape(index, count, outside = AgclioDesign.radii.cardGroup, inside = 0.dp),
    modifier = modifier,
    containerColor = containerColor,
    showDivider = showDivider,
    content = content
)

@Composable
fun DsGroupedListRow(
    shape: Shape,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    showDivider: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .dsSurfaceInnerRim(
                shape = shape,
                tier = DsSurfaceRimTier.TACTILE,
                enabled = containerColor.alpha > 0.01f,
            ),
        shape = shape,
        color = containerColor,
        contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface),
        border = null,
        tonalElevation = AgclioDesign.elevation.flat,
        shadowElevation = dsStaticCardShadow(isDark, containerColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxWidth(), content = content)
            if (showDivider) {
                DsInsetDivider()
            }
        }
    }
}
