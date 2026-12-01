package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.graphicsLayer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.domain.model.AiModel
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.ModelBrandLogo
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.models.formatCleanCountdown
import ai.antigem.domain.model.quotaPercentText
import ai.antigem.ui.models.quotaLeftColor

internal data class ComposerTierOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

internal data class ComposerPermissionOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

internal data class ComposerOptionGroup(val title: String, val options: List<ComposerTierOption>)
internal data class ComposerDetail(val title: String, val value: String)

/** Shared bottom placement for the three composer menus, excluding the 8dp shadow inset. */
internal val ComposerPopoverBottomOffset = 64.dp

private enum class PopoverExit { DISMISS, OPEN_PICKER }

@Composable
internal fun ComposerModelCardPopover(
    currentModel: AiModel,
    composerWidth: Dp,
    quotaWindows: List<QuotaWindowUi>,
    quotaSections: List<Pair<String, List<QuotaWindowUi>>> = emptyList(),
    quotaLoading: Boolean = false,
    quotaError: String? = null,
    workModes: List<ComposerTierOption>,
    tierOptions: List<ComposerTierOption>,
    permissionOptions: List<ComposerPermissionOption>,
    permissionTitle: String? = null,
    additionalOptions: List<ComposerOptionGroup> = emptyList(),
    details: List<ComposerDetail> = emptyList(),
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
    agentExtraControls: (@Composable () -> Unit)? = null,
) {
    var exit by remember { mutableStateOf<PopoverExit?>(null) }
    val reducedMotion = AntiGemDesign.reducedMotion
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val dismiss by rememberUpdatedState(onDismiss)
    val openFullPicker by rememberUpdatedState(onOpenFullPicker)

    LaunchedEffect(exit, reducedMotion) {
        val action = exit
        if (action == null) {
            if (reducedMotion) visibility.snapTo(1f)
            else visibility.animateTo(1f, AppMotion.popoverReveal(open = true))
        } else {
            if (!reducedMotion) {
                visibility.animateTo(0f, AppMotion.popoverReveal(open = false))
            }
            dismiss()
            if (action == PopoverExit.OPEN_PICKER) openFullPicker()
        }
    }
    Dialog(
        onDismissRequest = {
            if (exit == null) {
                exit = PopoverExit.DISMISS
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ai.antigem.ui.designsystem.ApplyPlainPopoverWindow(
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL,
            yOffsetDp = ComposerPopoverBottomOffset,
            matchParentWidth = true
        )
        // The measured composer surface is the source of truth for the card width.
        Box(
            modifier = Modifier.fillMaxWidth()
                .graphicsLayer {
                    val progress = visibility.value
                    alpha = progress
                    translationY = if (reducedMotion) 0f else AppMotion.PopoverRevealOffsetDp.dp.toPx() * (1f - progress)
                }
                // Keep the Compose shadow inside the same animated layer as the card.
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.width(composerWidth),
                contentPadding = PaddingValues(0.dp),
                cornerRadius = AntiGemDesign.radii.composer,
                backdrop = true
            ) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    val sections = quotaSections.ifEmpty {
                        if (quotaWindows.isEmpty()) emptyList() else listOf("" to quotaWindows)
                    }
                    if (sections.isNotEmpty() || quotaLoading || !quotaError.isNullOrBlank()) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (sections.isNotEmpty()) {
                                ComposerQuotaRows(sections)
                            }
                            if (quotaLoading || !quotaError.isNullOrBlank()) {
                                Text(
                                    if (quotaLoading) "正在更新额度…" else quotaError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (quotaLoading) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(14.dp)).clickable(enabled = exit == null, role = Role.Button) {
                                exit = PopoverExit.OPEN_PICKER
                            }.heightIn(min = 48.dp).padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelBrandLogo(
                            modelId = currentModel.id, displayName = currentModel.displayName, family = currentModel.family,
                            size = 30.dp, tone = BrandLogoTone.BrandColor
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.chat_controls_current_model),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                currentModel.displayName,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            Modifier.size(30.dp).clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(DsRoundedIcons.Right, null, tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp))
                        }
                    }
                    if (currentModel.nativeMaxTokens != null || currentModel.nativeMaxOutputTokens != null ||
                        currentModel.nativeContextOptions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            var nativeConfigExpanded by remember(currentModel.id) { mutableStateOf(false) }
                            DsDisclosureHeader(title = "原生模型配置", expanded = nativeConfigExpanded,
                                onToggle = { nativeConfigExpanded = !nativeConfigExpanded }, compact = true)
                            DsExpandableContent(expanded = nativeConfigExpanded) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    currentModel.nativeMaxTokens?.let {
                                        Text("模型报告最大 Token：$it", style = MaterialTheme.typography.bodySmall)
                                    }
                                    currentModel.nativeMaxOutputTokens?.let {
                                        Text("最大输出 Token：$it", style = MaterialTheme.typography.bodySmall)
                                    }
                                    if (currentModel.nativeContextOptions.isNotEmpty()) {
                                        Text("可用上下文选项（只读）", style = MaterialTheme.typography.labelSmall)
                                        currentModel.nativeContextOptions.forEach { option ->
                                            Text(option.name + if (option.expensive) " · 高消耗" else "",
                                                style = MaterialTheme.typography.bodySmall)
                                            if (option.description.isNotBlank())
                                                Text(option.description, style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Text("模型配置不等于当前会话的实际上下文窗口。", style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    if (workModes.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(DsRoundedIcons.Lightbulb, stringResource(R.string.chat_controls_work_mode), workModes, track = true)
                    }
                    if (tierOptions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(DsRoundedIcons.Reasoning, "推理档位", tierOptions, track = false)
                    }
                    additionalOptions.filter { it.options.isNotEmpty() }.forEach { group ->
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(DsRoundedIcons.Reasoning, group.title, group.options, track = true)
                    }
                    if (permissionOptions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(
                            icon = DsRoundedIcons.Security,
                            title = permissionTitle?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.chat_controls_permission),
                            options = permissionOptions.map { option ->
                                ComposerTierOption(option.id, option.label, option.selected, option.onSelect)
                            },
                            track = false,
                            compactPermissionLabels = true
                        )
                    }
                    if (agentExtraControls != null) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                            agentExtraControls()
                        }
                    }
                    if (details.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        details.forEach { detail ->
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(detail.title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Text(detail.value, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlOptions(
    icon: ImageVector,
    title: String,
    options: List<ComposerTierOption>,
    track: Boolean,
    compactPermissionLabels: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val optionStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val compactWidth = if (track && options.size <= 3) {
            val textWidth = options.sumOf { option ->
                textMeasurer.measure(
                    AnnotatedString(option.label), style = optionStyle, maxLines = 1, softWrap = false
                ).size.width
            }
            maxOf(144.dp, with(density) { textWidth.toDp() } + 12.dp * options.size + 8.dp)
        } else 0.dp
        // Keep simple work modes inline; larger or longer model-specific sets get a full-width track.
        val titleWidth = with(density) {
            textMeasurer.measure(AnnotatedString(title), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, softWrap = false).size.width.toDp()
        } + 28.dp
        // Inline controls leave breathing room between the measured heading and the selector.
        // Preserve the content minimum on narrow screens; longer sets use two rows.
        val inlineAvailable = maxWidth - titleWidth - 16.dp
        val compact = compactWidth > 0.dp && inlineAvailable >= compactWidth + 10.dp && density.fontScale <= 1.3f
        val inlineSelectorWidth = maxOf(compactWidth, inlineAvailable - 28.dp)
        val label: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
        }
        if (compact) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                label()
                ControlSelector(options, Modifier.width(inlineSelectorWidth), compactPermissionLabels)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.padding(horizontal = 8.dp)) { label() }
                ControlSelector(options, Modifier.fillMaxWidth().padding(horizontal = 4.dp), compactPermissionLabels)
            }
        }
    }
}

@Composable
private fun ControlSelector(
    options: List<ComposerTierOption>,
    modifier: Modifier,
    compactPermissionLabels: Boolean = false
) {
    if (options.isEmpty()) return
    val selectedId = options.firstOrNull { it.selected }?.id
    val shortLabels = options.map { option ->
        if (compactPermissionLabels) compactPermissionLabel(option.label) else option.label
    }
    // If abbreviated labels collide, preserve their original, distinguishable labels.
    val labels = if (shortLabels.distinct().size == shortLabels.size) shortLabels else options.map { it.label }
    val segmentOptions = remember(options, labels) {
        options.mapIndexed { index, option ->
            DsSegmentOption(value = option.id, label = labels[index], contentDescription = option.label)
        }
    }
    val textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val inset = DsSlidingSelectorSize.Compact.inset
        val spacing = 1.dp
        val textWidths = labels.map { label ->
            textMeasurer.measure(
                text = AnnotatedString(label), style = textStyle, maxLines = 1, softWrap = false
            ).size.width
        }
        // Allocate in pixels so measured labels, rounded padding and segment widths fit exactly.
        val available = with(density) {
            (constraints.maxWidth - 2 * inset.roundToPx() -
                spacing.roundToPx() * (options.size - 1)).coerceAtLeast(0)
        }
        val minPadding = with(density) { 5.dp.roundToPx() * 2 }
        val minWidths = textWidths.map { it + minPadding }
        val scroll = minWidths.sum() > available
        val equalWidth = !scroll && (minWidths.maxOrNull() ?: 0) <= available / options.size
        val widths = if (scroll) {
            // Small-screen / large-font fallback: preserve full text and a single row.
            val scrollPadding = with(density) { 8.dp.roundToPx() * 2 }
            textWidths.map { it + scrollPadding }
        } else {
            val baseWidths = if (equalWidth) List(options.size) { 0 } else minWidths
            val remaining = available - baseWidths.sum()
            baseWidths.mapIndexed { index, base ->
                base + remaining / options.size + if (index < remaining % options.size) 1 else 0
            }
        }
        val widthsById = options.mapIndexed { index, option -> option.id to widths[index] }.toMap()
        DsSlidingSelector(
            options = segmentOptions,
            selected = selectedId.orEmpty(),
            onSelect = { id ->
                options.firstOrNull { it.id == id }?.let { option ->
                    if (!option.selected) option.onSelect()
                }
            },
            modifier = if (scroll) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier.fillMaxWidth(),
            style = DsSlidingSelectorStyle.HighContrast,
            containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
            equalWidth = false,
            size = DsSlidingSelectorSize.Compact,
            itemSpacing = spacing,
            itemContentPadding = PaddingValues(vertical = DsSlidingSelectorSize.Compact.verticalPadding),
            textStyle = textStyle
        ) { option, _, contentColor ->
            Box(
                modifier = Modifier.width(with(density) { widthsById.getValue(option.value).toDp() }),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    style = textStyle,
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
    else -> label
}

private data class ComposerQuotaRow(
    val window: QuotaWindowUi,
    val percent: String,
    val reset: String
)

@Composable
private fun ComposerQuotaRows(sections: List<Pair<String, List<QuotaWindowUi>>>) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
    val valueStyle = MaterialTheme.typography.bodySmall.copy(
        fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"
    )
    val resetStyle = MaterialTheme.typography.labelMedium
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val rows = sections.map { (title, windows) ->
        title to windows.map { window ->
            ComposerQuotaRow(window, quotaPercentText(window.remaining, window.oneDecimal),
                formatCleanCountdown(window.resetIso, window.countdown))
        }
    }
    val allRows = rows.flatMap { it.second }
    if (allRows.isEmpty()) return
    fun measuredWidth(values: List<String>, style: androidx.compose.ui.text.TextStyle): Dp =
        with(density) {
            (values.maxOfOrNull { value ->
                measurer.measure(AnnotatedString(value), style = style, maxLines = 1, softWrap = false).size.width
            } ?: 0).toDp()
        }
    val labelWidth = measuredWidth(allRows.map { it.window.label }, labelStyle)
    val percentWidth = measuredWidth(allRows.map { it.percent }, valueStyle)
    val resetWidth = measuredWidth(allRows.map { it.reset }, resetStyle)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val hasReset = allRows.any { it.reset.isNotBlank() }
        val horizontal = maxWidth >= labelWidth + percentWidth + resetWidth +
            gap * (if (hasReset) 3 else 2) + 48.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEach { (title, entries) ->
                if (title.isNotBlank()) {
                    Text(title, style = resetStyle, color = colors.onSurfaceVariant)
                }
                entries.forEach { entry ->
                    if (horizontal) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(entry.window.label, Modifier.width(labelWidth), style = labelStyle,
                                color = colors.onSurfaceVariant, maxLines = 1)
                            ComposerQuotaTrack(entry.window, Modifier.weight(1f))
                            Text(entry.percent, Modifier.width(percentWidth), style = valueStyle,
                                color = colors.onSurface, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            if (hasReset) {
                                Text(entry.reset, Modifier.width(resetWidth), style = resetStyle,
                                    color = colors.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            }
                        }
                    } else {
                        // Narrow screens and accessibility font sizes retain every value without clipping.
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.window.label, Modifier.weight(1f), style = labelStyle,
                                    color = colors.onSurfaceVariant)
                                Text(entry.percent, style = valueStyle, color = colors.onSurface)
                            }
                            ComposerQuotaTrack(entry.window, Modifier.fillMaxWidth())
                            if (entry.reset.isNotBlank()) {
                                Text(entry.reset, style = resetStyle, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerQuotaTrack(window: QuotaWindowUi, modifier: Modifier) {
    Box(
        modifier = modifier.height(4.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    ) {
        Box(
            Modifier.fillMaxHeight().fillMaxWidth(window.remaining.coerceIn(0f, 1f))
                .clip(CircleShape).background(quotaLeftColor(window.remaining))
        )
    }
}
