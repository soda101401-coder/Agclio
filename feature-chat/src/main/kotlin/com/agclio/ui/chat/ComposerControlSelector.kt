package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentControlType
import com.agclio.data.agent.canRenderSwitch
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import com.agclio.ui.designsystem.DsSwitch
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ControlBlock(
    title: String,
    options: List<ComposerControlOption>,
    compactPermissionLabels: Boolean = false,
    type: AgentControlType = AgentControlType.SELECT,
    allowBooleanSwitch: Boolean = true,
    status: String? = null,
    unmatchedSelection: Boolean = false,
    thinkingToggle: ComposerOptionGroup? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val optionIds = remember(options) { options.map { it.id } }
    if (type == AgentControlType.READ_ONLY) {
        Text(title, modifier.padding(start = 2.dp), style = MaterialTheme.typography.labelMedium, color = composerPanelSecondaryTextColor())
        return
    }
    val booleanChoice = allowBooleanSwitch && type.canRenderSwitch(options.firstOrNull { it.selected }?.id, optionIds)
    if (booleanChoice) {
        Row(
            modifier.padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                if (status != null) Text(status, style = MaterialTheme.typography.labelSmall,
                    color = composerPanelSecondaryTextColor())
            }
            ControlSelector(options, Modifier, booleanToggle = true, enabled = enabled)
        }
        return
    }
    val hasSelection = options.any { it.selected }
    val hintText = when {
        unmatchedSelection -> stringResource(R.string.composer_hint_unmatched)
        status != null -> null
        !hasSelection && title == stringResource(R.string.composer_permission_custom) -> stringResource(R.string.composer_hint_custom)
        !hasSelection && title == stringResource(R.string.composer_permission_syncing) -> stringResource(R.string.composer_hint_pending)
        else -> null
    }
    Column(modifier = modifier) {
        val secondaryColor = composerPanelSecondaryTextColor()
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = secondaryColor)
            (status ?: hintText)?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = secondaryColor, maxLines = 1) }
            thinkingToggle?.let { toggle ->
                val selected = toggle.options.firstOrNull { it.selected }?.id
                val known = toggle.type.canRenderSwitch(selected, toggle.options.map { it.id })
                val toggleStatus = composerControlStatus(toggle.transition, toggle.options)
                if (toggleStatus != null) Text(toggleStatus, style = MaterialTheme.typography.labelSmall, color = secondaryColor, maxLines = 1)
                ControlSelector(toggle.options, (if (known) Modifier else Modifier.fillMaxWidth(0.5f))
                    .semantics { contentDescription = toggle.title }, booleanToggle = known, enabled = toggle.enabled)
            }
        }
        ControlSelector(options, Modifier.fillMaxWidth(), compactPermissionLabels, enabled = enabled)
    }
}

@Composable
private fun controlLabelStyle() =
    MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium)

@Composable
internal fun ControlSelector(
    options: List<ComposerControlOption>,
    modifier: Modifier,
    compactPermissionLabels: Boolean = false,
    booleanToggle: Boolean = false,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val selectedId = options.firstOrNull { it.selected }?.id
    val optionIds = remember(options) { options.map { it.id } }
    val confirmingLabel = stringResource(R.string.composer_confirming)
    val requestedId = options.firstOrNull { it.requested && (it.confirming || it.prepared) }?.id
    val preparedChoice = options.firstOrNull { it.requested && it.prepared }
    // Keep the pill on the user's requested target while confirming or prepared;
    // it snaps back to selectedId automatically if the backend rejects the write.
    val sliderSelectionId = requestedId ?: selectedId
    val preparedLabel = preparedChoice?.let { stringResource(R.string.composer_control_next_value, it.label) }
    val latestOptions by rememberUpdatedState(options)
    val latestSelectedId by rememberUpdatedState(selectedId)
    val latestRequestedId by rememberUpdatedState(requestedId)
    val canSelect by rememberUpdatedState(enabled)
    fun select(id: String) {
        if (!canSelect) return
        val currentId = latestRequestedId ?: latestSelectedId
        if (id == currentId) return
        val option = latestOptions.firstOrNull { it.id == id } ?: return
        option.onSelect()
    }
    if (booleanToggle) {
        DsSwitch(checked = (requestedId ?: selectedId) == "true", enabled = enabled, modifier = modifier,
            onCheckedChange = { select(it.toString()) })
        return
    }
    val labels = remember(options, compactPermissionLabels) {
        val shortLabels = options.map { option ->
            if (compactPermissionLabels) compactPermissionLabel(option.label) else option.label
        }
        // If abbreviated labels collide, preserve their original, distinguishable labels.
        if (shortLabels.distinct().size == shortLabels.size) shortLabels else options.map { it.label }
    }
    val segmentOptions = remember(options, labels, preparedChoice, preparedLabel) {
        options.mapIndexed { index, option ->
            DsSegmentOption<String?>(value = option.id, label = labels[index],
                contentDescription = if (option.id == preparedChoice?.id) preparedLabel ?: option.label else option.label)
        }
    }
    val textStyle = controlLabelStyle()
    val touch = AgclioDesign.sizes.touchTarget
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val inset = DsSlidingSelectorSize.Slim.inset
        val spacing = 1.dp
        val measureStyle = remember(textStyle) { textStyle.copy(fontWeight = FontWeight.SemiBold) }
        val textWidths = remember(labels, measureStyle, density, textMeasurer) {
            labels.map { label ->
                textMeasurer.measure(
                    text = AnnotatedString(label), style = measureStyle, maxLines = 1, softWrap = false
                ).size.width
            }
        }
        // Allocate in pixels so measured labels, rounded padding and segment widths fit exactly.
        val layoutMetrics = remember(textWidths, constraints.maxWidth, density, optionIds, touch) {
            val available = with(density) {
                (constraints.maxWidth - 2 * inset.roundToPx() -
                    spacing.roundToPx() * (optionIds.size - 1)).coerceAtLeast(0)
            }
            val minPadding = with(density) { 5.dp.roundToPx() * 2 }
            val minTouch = with(density) { touch.roundToPx() }
            val minWidths = textWidths.map { maxOf(it + minPadding, minTouch) }
            val scroll = minWidths.sum() > available
            val equalWidth = !scroll && (minWidths.maxOrNull() ?: 0) <= available / optionIds.size
            val widths = if (scroll) {
                // Small-screen / large-font fallback: preserve full text and a single row.
                val scrollPadding = with(density) { 8.dp.roundToPx() * 2 }
                textWidths.map { maxOf(it + scrollPadding, minTouch) }
            } else {
                val baseWidths = if (equalWidth) List(optionIds.size) { 0 } else minWidths
                val remaining = available - baseWidths.sum()
                baseWidths.mapIndexed { index, base ->
                    base + remaining / optionIds.size + if (index < remaining % optionIds.size) 1 else 0
                }
            }
            Triple(scroll, widths, optionIds.zip(widths).toMap())
        }
        val (scroll, widths, widthsById) = layoutMetrics
        val scrollState = rememberScrollState()
        val viewport = constraints.maxWidth
        val reducedMotion = AgclioDesign.reducedMotion
        LaunchedEffect(scroll, sliderSelectionId, widths, viewport, reducedMotion) {
            val index = options.indexOfFirst { it.id == sliderSelectionId }
            if (scroll && index >= 0) {
                val gap = with(density) { spacing.roundToPx() }
                val left = with(density) { inset.roundToPx() } + widths.take(index).sum() + index * gap
                val right = left + widths[index]
                val target = when {
                    left < scrollState.value -> left
                    right > scrollState.value + viewport -> right - viewport
                    else -> scrollState.value
                }
                val clamped = target.coerceIn(0, scrollState.maxValue)
                if (reducedMotion) scrollState.scrollTo(clamped) else scrollState.animateScrollTo(clamped)
            }
        }
        DsSlidingSelector(
            options = segmentOptions,
            enabled = enabled,
            selected = sliderSelectionId,
            allowReselect = requestedId != null && requestedId != sliderSelectionId,
            onSelect = { id -> id?.let(::select) },
            modifier = (if (scroll) Modifier.fillMaxWidth().horizontalScroll(scrollState) else Modifier.fillMaxWidth())
                .semantics { if (options.any { it.confirming }) stateDescription = confirmingLabel },
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = false,
            size = DsSlidingSelectorSize.Slim,
            minTouchHeight = touch,
            // If labels overflow, swiping must reveal offscreen choices rather than select a different permission.
            dragToSelect = !scroll,
            itemSpacing = spacing,
            itemContentPadding = PaddingValues(vertical = DsSlidingSelectorSize.Slim.verticalPadding),
            textStyle = textStyle
        ) { option, isHighlighted, contentColor ->
            Box(
                modifier = Modifier.width(with(density) { widthsById.getValue(requireNotNull(option.value)).toDp() }),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    style = textStyle.copy(
                        fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = contentColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

private fun compactPermissionLabel(label: String): String = when (label) {
    "手动确认" -> "手动"
    "自动执行" -> "自动"
    "默认权限" -> "默认"
    "计划模式" -> "计划"
    "工作区可写" -> "工作区"
    "完整访问", "完全访问", "完整" -> "完全"
    else -> label
}
