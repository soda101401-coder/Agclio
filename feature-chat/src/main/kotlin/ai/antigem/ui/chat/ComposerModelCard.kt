package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.canRenderSwitch
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.runtime.key
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect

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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntRect
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.DsCompactPopoverMotion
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
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.models.formatCleanCountdown
import ai.antigem.domain.model.quotaPercentText
import ai.antigem.ui.models.quotaLeftColor

internal data class ComposerControlOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val requested: Boolean = false,
    val confirmedWrite: Boolean = false,
    val confirming: Boolean = false,
    val description: String = "",
    val onSelect: () -> Unit = {},
)

internal data class ComposerOptionGroup(
    val category: AgentControlCategory,
    val title: String,
    val options: List<ComposerControlOption>,
    val advanced: Boolean = category !in CORE_COMPOSER_CATEGORIES,
    val id: String = title,
    val type: AgentControlType = AgentControlType.SELECT,
)

private enum class PopoverExit { DISMISS, OPEN_PICKER }

@Composable
internal fun ComposerModelCardPopover(
    currentModel: AiModel,
    composerWidth: Dp,
    anchor: IntRect,
    quotaWindows: List<QuotaWindowUi>,
    quotaSections: List<Pair<String, List<QuotaWindowUi>>> = emptyList(),
    quotaLoading: Boolean = false,
    quotaError: String? = null,
    executionModes: List<ComposerControlOption> = emptyList(),
    controlGroups: List<ComposerOptionGroup>,
    extraActions: List<Pair<String, () -> Unit>> = emptyList(),
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    var exit by remember { mutableStateOf<PopoverExit?>(null) }
    var showAdvanced by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeBottom = WindowInsets.ime.getBottom(density)
    val topSafe = WindowInsets.statusBars.getTop(density)
    val scroll = rememberScrollState()
    var viewportHeight by remember { mutableIntStateOf(0) }
    var requestedImeHide by remember { mutableStateOf(false) }
    val availableHeight = (anchor.top - topSafe - with(density) { 8.dp.roundToPx() }).coerceAtLeast(0)
    val maxCardHeight = with(density) { 520.dp.roundToPx() }

    // Measure the real scroll content, not a guessed height based on the number of controls.
    // The existing live capsule anchor follows the system IME animation after a hide request.
    LaunchedEffect(imeBottom, viewportHeight, scroll.maxValue, availableHeight, maxCardHeight, exit) {
        val overflow = scroll.maxValue
        if (exit == null && !requestedImeHide && imeBottom > 0 && viewportHeight > 0 &&
            overflow in 1 until Int.MAX_VALUE &&
            minOf(viewportHeight.toLong() + overflow, maxCardHeight.toLong()) > availableHeight
        ) {
            requestedImeHide = true
            keyboard?.hide()
        }
    }
    BackHandler(enabled = exit == null) { exit = PopoverExit.DISMISS }

    DsButtonAnchoredPopup(
        anchor = anchor,
        focusable = false,
        onDismissRequest = {
            if (exit == null) {
                exit = PopoverExit.DISMISS
            }
        }
    ) {
        // The measured composer surface is the source of truth for the card width.
        DsCompactPopoverMotion(
            closing = exit != null,
            onClosed = {
                val action = exit
                onDismiss()
                if (action == PopoverExit.OPEN_PICKER) onOpenFullPicker()
            },
            modifier = Modifier.width(composerWidth),
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.width(composerWidth),
                contentPadding = PaddingValues(0.dp),
                cornerRadius = AntiGemDesign.radii.composer,
                backdrop = true
            ) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 520.dp)
                        .onSizeChanged { viewportHeight = it.height }
                        .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                        .padding(horizontal = 8.dp, vertical = 8.dp)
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
                            .clip(RoundedCornerShape(AntiGemDesign.radii.md)).clickable(enabled = exit == null, role = Role.Button) {
                                exit = PopoverExit.OPEN_PICKER
                            }.heightIn(min = 48.dp).padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelBrandLogo(
                            modelId = currentModel.id, displayName = currentModel.displayName, family = currentModel.family,
                            size = ai.antigem.ui.components.BrandLogoSizes.Detail, tone = BrandLogoTone.BrandColor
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
                    if (executionModes.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(DsRoundedIcons.Lightbulb, "运行方式", executionModes)
                    }
                    val (primaryGroups, advancedOptions) = remember(controlGroups) {
                        val sorted = controlGroups
                            .filter { it.options.isNotEmpty() }
                            .sortedBy { cardCategoryOrder(it.category) }
                        sorted.partition { !it.advanced }
                    }
                    primaryGroups.forEach { group ->
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        key(group.id) { ComposerCapabilityOptions(group) }
                    }
                    if (advancedOptions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                .clickable { showAdvanced = !showAdvanced }.padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(if (showAdvanced) "收起更多会话选项" else "更多会话选项",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f))
                            Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(16.dp))
                        }
                        if (showAdvanced) advancedOptions.forEach { group ->
                            key(group.id) { ComposerCapabilityOptions(group) }
                        }
                    }
                    if (extraActions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        extraActions.forEach { (actionLabel, onAction) ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                    .clickable(enabled = exit == null, role = Role.Button) {
                                        exit = PopoverExit.DISMISS
                                        onAction()
                                    }.padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = actionLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    DsRoundedIcons.Right,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                }
            }
        }
    }
}

private fun cardCategoryOrder(category: AgentControlCategory): Int = when (category) {
    AgentControlCategory.MODE -> 0
    AgentControlCategory.REASONING -> 1
    AgentControlCategory.PERMISSION -> 2
    AgentControlCategory.SPEED -> 3
    AgentControlCategory.REVIEW -> 4
    AgentControlCategory.MODEL_CONFIG -> 5
    AgentControlCategory.MODEL -> 6
    AgentControlCategory.OTHER -> 7
}

private fun unifiedCardTitle(group: ComposerOptionGroup): String {
    val title = group.title.trim()
    if (title.contains("·") || title.contains("下一轮") || title.contains("待同步")) return title
    return when (group.category) {
        AgentControlCategory.MODE -> "模式"
        AgentControlCategory.REASONING -> "推理"
        AgentControlCategory.PERMISSION -> "权限"
        AgentControlCategory.SPEED -> "速度"
        else -> title
    }
}

/** One renderer for native and ACP controls. Native labels and choice IDs are preserved. */
@Composable
private fun ComposerCapabilityOptions(group: ComposerOptionGroup) {
    val icon = when (group.category) {
        AgentControlCategory.MODE -> DsRoundedIcons.Lightbulb
        AgentControlCategory.PERMISSION -> DsRoundedIcons.Security
        AgentControlCategory.MODEL, AgentControlCategory.MODEL_CONFIG -> DsRoundedIcons.Model
        AgentControlCategory.REASONING -> DsRoundedIcons.Reasoning
        AgentControlCategory.REVIEW -> DsRoundedIcons.Check
        AgentControlCategory.SPEED -> DsRoundedIcons.Bolt
        AgentControlCategory.OTHER -> DsRoundedIcons.Settings
    }
    ControlOptions(icon, unifiedCardTitle(group), group.options,
        compactPermissionLabels = group.category == AgentControlCategory.PERMISSION,
        type = group.type)
}

@Composable
private fun ControlOptions(
    icon: ImageVector,
    title: String,
    options: List<ComposerControlOption>,
    compactPermissionLabels: Boolean = false,
    type: AgentControlType = AgentControlType.SELECT,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val optionStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val titleStyle = MaterialTheme.typography.titleMedium
    val optionLabels = remember(options) { options.map { it.label } }
    val optionIds = remember(options) { options.map { it.id } }
    val booleanChoice = type.canRenderSwitch(options.firstOrNull { it.selected }?.id, optionIds)
    if (booleanChoice) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            ControlSelector(options, Modifier, booleanToggle = true)
        }
        options.firstOrNull { it.selected }?.description?.takeIf { it.isNotBlank() }?.let {
            Text(it, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val compactWidth = remember(optionLabels, optionStyle, density, textMeasurer) {
            if (optionLabels.size <= 3) {
                val textWidth = optionLabels.sumOf { label ->
                    textMeasurer.measure(
                        AnnotatedString(label), style = optionStyle, maxLines = 1, softWrap = false
                    ).size.width
                }
                maxOf(144.dp, with(density) { textWidth.toDp() } + 12.dp * optionLabels.size + 8.dp)
            } else 0.dp
        }
        // Keep simple work modes inline; larger or longer model-specific sets get a full-width track.
        val titleWidth = remember(title, titleStyle, density, textMeasurer) {
            with(density) {
                textMeasurer.measure(AnnotatedString(title), style = titleStyle,
                    maxLines = 1, softWrap = false).size.width.toDp()
            } + 28.dp
        }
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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.padding(horizontal = 8.dp)) { label() }
                ControlSelector(options, Modifier.fillMaxWidth().padding(horizontal = 4.dp), compactPermissionLabels)
            }
        }
    }
    options.firstOrNull { it.selected }?.description?.takeIf { it.isNotBlank() }?.let { description ->
        Text(description, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    }
}

@Composable
private fun ControlSelector(
    options: List<ComposerControlOption>,
    modifier: Modifier,
    compactPermissionLabels: Boolean = false,
    booleanToggle: Boolean = false,
) {
    if (options.isEmpty()) return
    val selectedId = options.firstOrNull { it.selected }?.id
    val optionIds = remember(options) { options.map { it.id } }
    val confirmedWrite = options.any { it.confirmedWrite }
    val requestedId = options.firstOrNull { it.requested }?.id
    var localPendingId by remember { mutableStateOf<String?>(null) }
    val pendingId = if (confirmedWrite) requestedId else localPendingId
    val visualId = pendingId ?: selectedId
    LaunchedEffect(optionIds, selectedId, localPendingId) {
        val local = localPendingId
        if (local != null && (local == selectedId || local !in optionIds)) localPendingId = null
    }
    // Only legacy fire-and-forget actions lack a result. Confirmed writes are reconciled by the chat owner.
    LaunchedEffect(localPendingId) {
        if (localPendingId != null) {
            delay(3000)
            localPendingId = null
        }
    }
    val latestOptions by rememberUpdatedState(options)
    val latestSelectedId by rememberUpdatedState(selectedId)
    val latestRequestedId by rememberUpdatedState(requestedId)
    val latestConfirmedWrite by rememberUpdatedState(confirmedWrite)
    fun select(id: String) {
        val currentId = if (latestConfirmedWrite) latestRequestedId ?: latestSelectedId else latestSelectedId
        if (id == currentId) return
        val option = latestOptions.firstOrNull { it.id == id } ?: return
        if (!latestConfirmedWrite) localPendingId = id
        option.onSelect()
    }
    if (booleanToggle) {
        DsSwitch(checked = visualId == "true", enabled = true,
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
    val segmentOptions = remember(options, labels) {
        options.mapIndexed { index, option ->
            DsSegmentOption<String?>(value = option.id, label = labels[index], contentDescription = option.label)
        }
    }
    val textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val inset = DsSlidingSelectorSize.Compact.inset
        val spacing = 1.dp
        val textWidths = remember(labels, textStyle, density, textMeasurer) {
            labels.map { label ->
                textMeasurer.measure(
                    text = AnnotatedString(label), style = textStyle, maxLines = 1, softWrap = false
                ).size.width
            }
        }
        // Allocate in pixels so measured labels, rounded padding and segment widths fit exactly.
        val layoutMetrics = remember(textWidths, constraints.maxWidth, density, optionIds) {
            val available = with(density) {
                (constraints.maxWidth - 2 * inset.roundToPx() -
                    spacing.roundToPx() * (optionIds.size - 1)).coerceAtLeast(0)
            }
            val minPadding = with(density) { 5.dp.roundToPx() * 2 }
            val minWidths = textWidths.map { it + minPadding }
            val scroll = minWidths.sum() > available
            val equalWidth = !scroll && (minWidths.maxOrNull() ?: 0) <= available / optionIds.size
            val widths = if (scroll) {
                // Small-screen / large-font fallback: preserve full text and a single row.
                val scrollPadding = with(density) { 8.dp.roundToPx() * 2 }
                textWidths.map { it + scrollPadding }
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
        LaunchedEffect(scroll, visualId, widths, viewport) {
            val index = options.indexOfFirst { it.id == visualId }
            if (scroll && index >= 0) {
                val gap = with(density) { spacing.roundToPx() }
                val left = with(density) { inset.roundToPx() } + widths.take(index).sum() + index * gap
                val right = left + widths[index]
                val target = when {
                    left < scrollState.value -> left
                    right > scrollState.value + viewport -> right - viewport
                    else -> scrollState.value
                }
                scrollState.animateScrollTo(target.coerceIn(0, scrollState.maxValue))
            }
        }
        DsSlidingSelector(
            options = segmentOptions,
            selected = visualId,
            onSelect = { id -> id?.let(::select) },
            modifier = (if (scroll) Modifier.fillMaxWidth().horizontalScroll(scrollState) else Modifier.fillMaxWidth())
                .semantics { if (options.any { it.confirming } || localPendingId != null) stateDescription = "正在确认设置" },
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = false,
            size = DsSlidingSelectorSize.Compact,
            itemSpacing = spacing,
            itemContentPadding = PaddingValues(vertical = DsSlidingSelectorSize.Compact.verticalPadding),
            textStyle = textStyle
        ) { option, _, contentColor ->
            Box(
                modifier = Modifier.width(with(density) { widthsById.getValue(requireNotNull(option.value)).toDp() }),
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
