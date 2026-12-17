package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.canRenderSwitch
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.runtime.key
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.dsJoinedActionPairMinWidth
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.theme.ThemeTokens
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.theme.AppMotion
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.platform.LocalContext

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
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
import androidx.compose.ui.unit.sp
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
import androidx.compose.ui.platform.LocalDensity
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.models.formatCleanCountdown
import ai.antigem.ui.models.localizedQuotaWindowLabel
import ai.antigem.domain.model.quotaPercentText
import ai.antigem.ui.models.quotaLeftColor

private enum class PopoverExit { DISMISS, OPEN_PICKER, OPEN_ACP_SETTINGS }

@Composable
internal fun ComposerModelCardPopover(
    currentModel: AiModel,
    composerSpan: IntRange,
    anchor: IntRect,
    quotaWindows: List<QuotaWindowUi>,
    quotaSections: List<Pair<String, List<QuotaWindowUi>>> = emptyList(),
    accountBalance: ComposerBalanceUi? = null,
    quotaLoading: Boolean = false,
    quotaError: String? = null,
    executionModes: List<ComposerControlOption> = emptyList(),
    controlGroups: List<ComposerOptionGroup>,
    extraActions: List<Pair<String, () -> Unit>> = emptyList(),
    onOpenAcpSessionSettings: (() -> Unit)? = null,
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    var exit by remember { mutableStateOf<PopoverExit?>(null) }
    val context = LocalContext.current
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

    // The button controls Y and motion. X comes from the actual input Surface, including split panes.
    val windowWidth = LocalWindowInfo.current.containerSize.width
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing
    val left = maxOf(composerSpan.first, safe.getLeft(density, direction))
    val right = minOf(composerSpan.last + 1, windowWidth - safe.getRight(density, direction))
    if (right <= left) return
    val composerWidth = with(density) { (right - left).toDp() }
    DsButtonAnchoredPopup(
        anchor = IntRect(left, anchor.top, right, anchor.bottom),
        motionAnchor = anchor,
        maxShadowInset = with(density) { minOf(left, windowWidth - right).toDp() },
        focusable = false,
        waitForFirstPlacement = true,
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
                when (action) {
                    PopoverExit.OPEN_PICKER -> onOpenFullPicker()
                    PopoverExit.OPEN_ACP_SETTINGS -> onOpenAcpSessionSettings?.invoke()
                    else -> Unit
                }
            },
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.width(composerWidth),
                contentPadding = PaddingValues(0.dp),
                cornerRadius = AgclioDesign.radii.composer,
                backdrop = true
            ) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 520.dp)
                        .onSizeChanged { viewportHeight = it.height }
                        .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                ) {
                    val sections = remember(quotaSections, quotaWindows) {
                        quotaSections.ifEmpty {
                            if (quotaWindows.isEmpty()) emptyList() else listOf("" to quotaWindows)
                        }
                    }
                    if (sections.isNotEmpty() || accountBalance != null || quotaLoading || !quotaError.isNullOrBlank()) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (accountBalance != null) {
                                ComposerBalanceRow(accountBalance, actionsEnabled = exit == null) { url ->
                                    if (exit == null && openAgentSignInBrowser(context, url)) {
                                        exit = PopoverExit.DISMISS
                                    }
                                }
                            }
                            if (sections.isNotEmpty()) {
                                ComposerQuotaRows(sections)
                            }
                            if (quotaLoading || !quotaError.isNullOrBlank()) {
                                Text(
                                    if (quotaLoading) stringResource(R.string.composer_panel_quota_refreshing) else quotaError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (quotaLoading) composerPanelSecondaryTextColor()
                                        else MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        DsHairlineDivider(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                        )
                    }

                    val executionModeTitle = stringResource(R.string.composer_panel_run_mode)
                    val unifiedControls = remember(executionModes, controlGroups, executionModeTitle) {
                        buildList {
                            if (executionModes.size > 1) {
                                add(
                                    ComposerOptionGroup(
                                        category = AgentControlCategory.OTHER,
                                        title = executionModeTitle,
                                        options = executionModes,
                                        advanced = false,
                                        id = "execution-mode"
                                    )
                                )
                            }
                            addAll(
                                controlGroups
                                    .filter { !it.advanced && (it.options.isNotEmpty() || it.type == AgentControlType.READ_ONLY) }
                                    .sortedBy { cardCategoryOrder(it.category) }
                            )
                        }
                    }
                    if (unifiedControls.isNotEmpty()) {
                        UnifiedControlsList(unifiedControls)
                        DsHairlineDivider(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                        )
                    }

                    if (onOpenAcpSessionSettings != null) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.acp_composer_more)) },
                            trailingIcon = { Icon(DsRoundedIcons.Right, contentDescription = null) },
                            enabled = exit == null,
                            onClick = { exit = PopoverExit.OPEN_ACP_SETTINGS },
                        )
                        DsHairlineDivider()
                    }
                    // Anchored bottom model row closest to the composer model pill.
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.md))
                            .clickable(enabled = exit == null, role = Role.Button) {
                                exit = PopoverExit.OPEN_PICKER
                            }
                            .heightIn(min = AgclioDesign.sizes.touchTarget)
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelBrandLogo(
                            modelId = currentModel.id, displayName = currentModel.displayName, family = currentModel.family,
                            size = ai.antigem.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor
                        )
                        val modelTitle = currentModel.displayName.ifBlank { currentModel.id }
                        val modelSubtitle = currentModel.id
                            .substringAfter('/')
                            .substringAfter(':')
                            .takeIf { it.isNotBlank() && !it.equals(modelTitle, ignoreCase = true) }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Text(
                                modelTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (modelSubtitle != null) {
                                Text(
                                    modelSubtitle,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = composerPanelSecondaryTextColor(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val secondaryColor = composerPanelSecondaryTextColor()
                            Text(
                                stringResource(R.string.composer_panel_switch),
                                style = MaterialTheme.typography.labelMedium,
                                color = secondaryColor
                            )
                            Icon(
                                DsRoundedIcons.Right,
                                contentDescription = null,
                                tint = secondaryColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    if (extraActions.isNotEmpty()) {
                        DsHairlineDivider(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                        )
                        extraActions.forEach { (actionLabel, onAction) ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.md))
                                    .clickable(enabled = exit == null, role = Role.Button) {
                                        exit = PopoverExit.DISMISS
                                        onAction()
                                    }.padding(horizontal = 6.dp, vertical = 10.dp),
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
                                    tint = composerPanelSecondaryTextColor(),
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

@Composable
private fun unifiedCardTitle(group: ComposerOptionGroup, keepDistinctTitle: Boolean = false): String {
    val title = group.title.trim()
    if (group.acp || group.type == AgentControlType.READ_ONLY) return title
    if (keepDistinctTitle && title.isNotBlank()) return title
    if (title.contains("·") || title.contains("下一轮") || title.startsWith("Next turn", ignoreCase = true) || title.contains("待同步")) return title
    return when (group.category) {
        AgentControlCategory.MODE -> stringResource(R.string.composer_panel_mode)
        AgentControlCategory.REASONING -> stringResource(R.string.composer_panel_reasoning)
        AgentControlCategory.PERMISSION -> stringResource(R.string.composer_panel_permission)
        AgentControlCategory.SPEED -> stringResource(R.string.composer_panel_speed)
        else -> title
    }
}

private fun ComposerOptionGroup.isPairableShortSelect(): Boolean {
    if (type != AgentControlType.SELECT || category == AgentControlCategory.MODE ||
        category == AgentControlCategory.REASONING || category == AgentControlCategory.PERMISSION
    ) return false
    val selectedId = options.firstOrNull { it.selected }?.id
    val optionIds = options.map { it.id }
    if (type.canRenderSwitch(selectedId, optionIds)) return false
    return options.size in 2..3 && options.sumOf { it.label.length } <= 14
}

@Composable
private fun UnifiedControlsList(groups: List<ComposerOptionGroup>) {
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)) {
        val canPair = maxWidth >= 276.dp && density.fontScale <= 1.3f
        val categoryCounts = remember(groups) { groups.groupingBy { it.category }.eachCount() }
        val titles = groups.map { unifiedCardTitle(it, keepDistinctTitle = (categoryCounts[it.category] ?: 0) > 1) }
        val titleById = remember(groups, titles) {
            groups.indices.associate { index -> groups[index].id to titles[index] }
        }
        val measurer = rememberTextMeasurer()
        val titleStyle = MaterialTheme.typography.labelMedium
        val labelStyle = controlLabelStyle()
        val touch = AgclioDesign.sizes.touchTarget
        val gap = AgclioDesign.spacing.md
        val modePairFits = remember(groups, titles, canPair, constraints.maxWidth, density,
            titleStyle, labelStyle, measurer, touch, gap) {
            canPair && groups.size >= 2 && groups[0].id == "execution-mode" &&
                groups[1].category == AgentControlCategory.MODE && with(density) {
                val column = (constraints.maxWidth - gap.roundToPx()) / 2
                (0..1).all { index ->
                    val group = groups[index]
                    group.type == AgentControlType.SELECT && group.options.size == 2 &&
                        !group.type.canRenderSwitch(group.options.firstOrNull { it.selected }?.id, group.options.map { it.id }) &&
                        measurer.measure(AnnotatedString(titles[index]), style = titleStyle,
                            maxLines = 1, softWrap = false).size.width + 2 * 2.dp.roundToPx() <= column &&
                        group.options.sumOf { option ->
                            maxOf(touch.roundToPx(), measurer.measure(AnnotatedString(option.label), style = labelStyle,
                                maxLines = 1, softWrap = false).size.width + 2 * 5.dp.roundToPx())
                        } + 2 * DsSlidingSelectorSize.Compact.inset.roundToPx() + 1.dp.roundToPx() <= column
                }
            }
        }
        val rows = remember(groups, canPair, modePairFits) {
            buildList<List<ComposerOptionGroup>> {
                var i = 0
                while (i < groups.size) {
                    val current = groups[i]
                    val next = groups.getOrNull(i + 1)
                    if (next != null && ((i == 0 && modePairFits) ||
                        (canPair && current.isPairableShortSelect() && next.isPairableShortSelect()))) {
                        add(listOf(current, next))
                        i += 2
                    } else {
                        add(listOf(current))
                        i += 1
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            rows.forEach { rowGroups ->
                if (rowGroups.size == 2) {
                    val left = rowGroups[0]
                    val right = rowGroups[1]
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalAlignment = Alignment.Top
                    ) {
                        key(left.id) {
                            ControlBlock(
                                title = titleById[left.id] ?: left.title.trim(),
                                options = left.options,
                                compactPermissionLabels = left.category == AgentControlCategory.PERMISSION,
                                type = left.type,
                                modifier = Modifier.weight(left.options.size.coerceAtLeast(2).toFloat())
                            )
                        }
                        key(right.id) {
                            ControlBlock(
                                title = titleById[right.id] ?: right.title.trim(),
                                options = right.options,
                                compactPermissionLabels = right.category == AgentControlCategory.PERMISSION,
                                type = right.type,
                                modifier = Modifier.weight(right.options.size.coerceAtLeast(2).toFloat())
                            )
                        }
                    }
                } else {
                    val single = rowGroups[0]
                    key(single.id) {
                        ControlBlock(
                            title = titleById[single.id] ?: single.title.trim(),
                            options = single.options,
                            compactPermissionLabels = single.category == AgentControlCategory.PERMISSION,
                            type = single.type,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlBlock(
    title: String,
    options: List<ComposerControlOption>,
    compactPermissionLabels: Boolean = false,
    type: AgentControlType = AgentControlType.SELECT,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val optionIds = remember(options) { options.map { it.id } }
    if (type == AgentControlType.READ_ONLY) {
        Text(title, modifier.padding(start = 2.dp), style = MaterialTheme.typography.labelMedium, color = composerPanelSecondaryTextColor())
        return
    }
    val booleanChoice = type.canRenderSwitch(options.firstOrNull { it.selected }?.id, optionIds)
    if (booleanChoice) {
        Row(
            modifier.padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            ControlSelector(options, Modifier, booleanToggle = true)
        }
        return
    }
    val hasSelection = options.any { it.selected }
    val hintText = when {
        !hasSelection && title == stringResource(R.string.composer_permission_custom) -> stringResource(R.string.composer_hint_custom)
        !hasSelection && title == stringResource(R.string.composer_permission_syncing) -> stringResource(R.string.composer_hint_pending)
        !hasSelection && options.isNotEmpty() -> stringResource(R.string.composer_hint_unmatched)
        else -> null
    }
    Column(modifier = modifier) {
        val secondaryColor = composerPanelSecondaryTextColor()
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = secondaryColor)
            if (hasSelection && (title == stringResource(R.string.composer_next_permissions) ||
                    title == stringResource(R.string.codex_control_next_turn_speed))) {
                Text(stringResource(R.string.composer_applies_on_send), style = MaterialTheme.typography.labelSmall, color = secondaryColor)
            }
        }
        ControlSelector(options, Modifier.fillMaxWidth(), compactPermissionLabels)
        hintText?.let { hint ->
            Text(
                text = hint,
                style = MaterialTheme.typography.labelSmall,
                color = secondaryColor.copy(alpha = 0.90f),
                modifier = Modifier.padding(start = 2.dp)
            )
        }
    }
}

@Composable
private fun controlLabelStyle() =
    MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium)

@Composable
internal fun ControlSelector(
    options: List<ComposerControlOption>,
    modifier: Modifier,
    compactPermissionLabels: Boolean = false,
    booleanToggle: Boolean = false,
) {
    if (options.isEmpty()) return
    val selectedId = options.firstOrNull { it.selected }?.id
    val optionIds = remember(options) { options.map { it.id } }
    val confirmedWrite = options.any { it.confirmedWrite }
    val confirmingLabel = stringResource(R.string.composer_confirming)
    val requestedId = options.firstOrNull { it.requested }?.id
    var localPendingId by remember { mutableStateOf<String?>(null) }
    val nativeOnly = options.first().nativeSnapshotOnly
    val pendingId = if (nativeOnly) null else if (confirmedWrite) requestedId else localPendingId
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
        if (!latestConfirmedWrite && !nativeOnly) localPendingId = id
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
    val textStyle = controlLabelStyle()
    val touch = AgclioDesign.sizes.touchTarget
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
                .semantics { if (options.any { it.confirming } || localPendingId != null) stateDescription = confirmingLabel },
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = false,
            unselectedContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.94f),
            size = DsSlidingSelectorSize.Compact,
            minTouchHeight = touch,
            // If labels overflow, swiping must reveal offscreen choices rather than select a different permission.
            dragToSelect = !scroll,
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

@Composable
private fun composerPanelSecondaryTextColor(): Color {
    val colors = MaterialTheme.colorScheme
    return lerp(colors.onSurfaceVariant, colors.onSurface, if (ai.antigem.theme.isAppInDarkTheme()) 0.62f else 0.64f)
}

private fun compactPermissionLabel(label: String): String = when (label) {
    "手动确认" -> "手动"
    "自动执行" -> "自动"
    "默认权限" -> "默认"
    "计划模式" -> "计划"
    else -> label
}

@Composable
private fun ComposerBalanceRow(
    balance: ComposerBalanceUi,
    actionsEnabled: Boolean,
    onOpenAccountLink: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val reducedMotion = AgclioDesign.reducedMotion
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val label = stringResource(R.string.composer_panel_balance)
    val topUpLabel = stringResource(R.string.composer_panel_balance_top_up)
    val detailsLabel = stringResource(R.string.composer_panel_balance_details)
    val labelStyle = MaterialTheme.typography.labelMedium
    val valueStyle = MaterialTheme.typography.headlineSmall.copy(
        fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"
    )
    val topUp = DsAction(topUpLabel, { balance.topUpUrl?.let(onOpenAccountLink) },
        enabled = actionsEnabled && balance.topUpUrl != null, leadingIcon = DsRoundedIcons.CircleAdd)
    val details = DsAction(detailsLabel, { balance.usageUrl?.let(onOpenAccountLink) },
        enabled = actionsEnabled && balance.usageUrl != null, leadingIcon = DsRoundedIcons.Receipt)
    val surface = dsGroupedCardColor()
    val rawTone = when {
        balance.totalText == null -> colors.onSurfaceVariant
        balance.isLow -> QuotaRed
        else -> QuotaGreen
    }
    // Keep the shared semantic hue while meeting contrast on both the panel and tinted wallet.
    val walletFill = if (balance.totalText == null) colors.surfaceContainerHighest
        else rawTone.copy(alpha = 0.12f).compositeOver(surface)
    val balanceTone = remember(rawTone, colors.onSurface, surface, walletFill) {
        (0..10).asSequence().map { lerp(rawTone, colors.onSurface, it / 10f) }
            .firstOrNull { ThemeTokens.contrast(it, surface) >= 4.5f && ThemeTokens.contrast(it, walletFill) >= 4.5f }
            ?: colors.onSurface
    }
    val gap = AgclioDesign.spacing.sm
    val iconSize = 44.dp
    val displayTotal = balance.totalText ?: "—"
    val summaryWidth = remember(label, displayTotal, labelStyle, valueStyle, density, measurer, iconSize, gap) {
        fun textWidth(text: String, style: androidx.compose.ui.text.TextStyle): Dp = with(density) {
            measurer.measure(AnnotatedString(text), style = style, maxLines = 1, softWrap = false).size.width.toDp()
        }
        iconSize + gap + maxOf(textWidth(label, labelStyle), textWidth(displayTotal, valueStyle))
    }
    val actionWidth = dsJoinedActionPairMinWidth(topUp, details)
    val summary: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(iconSize).clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(walletFill),
                contentAlignment = Alignment.Center
            ) {
                Icon(DsRoundedIcons.Wallet, contentDescription = null, tint = balanceTone,
                    modifier = Modifier.size(26.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = labelStyle, color = composerPanelSecondaryTextColor())
                AnimatedContent(
                    targetState = balance.totalText,
                    transitionSpec = { AppMotion.Transitions.capsuleContent(reducedMotion) },
                    label = "accountBalance"
                ) { value ->
                    Text(value ?: "—", style = valueStyle,
                        color = balanceTone)
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= summaryWidth + gap + actionWidth) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically) {
                summary(Modifier.weight(1f))
                DsJoinedActionPair(topUp, details)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                summary(Modifier.fillMaxWidth())
                DsJoinedActionPair(topUp, details, Modifier.fillMaxWidth())
            }
        }
    }
}

private data class ComposerQuotaRow(
    val window: QuotaWindowUi,
    val percent: String,
    val reset: String
)

private data class QuotaRowMetrics(
    val labelWidth: Dp,
    val percentWidth: Dp,
    val resetWidth: Dp,
    val hasReset: Boolean,
    val labelWidths: Map<String, Dp>,
    val headlineWidths: Map<String, Dp>,
    val resetWidths: Map<String, Dp>,
)

@Composable
private fun ComposerQuotaRows(sections: List<Pair<String, List<QuotaWindowUi>>>) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
    val valueStyle = MaterialTheme.typography.bodySmall.copy(
        fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"
    )
    val resetStyle = MaterialTheme.typography.labelMedium
    val headlineStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val rows = sections.map { (title, windows) ->
        title to windows.map { window ->
            ComposerQuotaRow(window.copy(label = localizedQuotaWindowLabel(window.label)), quotaPercentText(window.remaining, window.oneDecimal),
                formatCleanCountdown(window.resetIso, window.countdown))
        }
    }
    val allRows = remember(rows) { rows.flatMap { it.second } }
    if (allRows.isEmpty()) return
    val quotaMetrics = remember(allRows, labelStyle, valueStyle, resetStyle, headlineStyle, density, measurer) {
        fun measureDp(value: String, style: androidx.compose.ui.text.TextStyle): Dp = with(density) {
            measurer.measure(AnnotatedString(value), style = style, maxLines = 1, softWrap = false).size.width.toDp()
        }
        val labelWidths = allRows.associate { it.window.label to measureDp(it.window.label, labelStyle) }
        val percentWidths = allRows.associate { it.percent to measureDp(it.percent, valueStyle) }
        val headlineWidths = allRows.associate { it.percent to measureDp(it.percent, headlineStyle) }
        val resetWidths = allRows.associate { it.reset to measureDp(it.reset, resetStyle) }
        QuotaRowMetrics(
            labelWidth = labelWidths.values.maxOrNull() ?: 0.dp,
            percentWidth = percentWidths.values.maxOrNull() ?: 0.dp,
            resetWidth = resetWidths.values.maxOrNull() ?: 0.dp,
            hasReset = allRows.any { it.reset.isNotBlank() },
            labelWidths = labelWidths,
            headlineWidths = headlineWidths,
            resetWidths = resetWidths,
        )
    }
    val labelWidth = quotaMetrics.labelWidth
    val percentWidth = quotaMetrics.percentWidth
    val resetWidth = quotaMetrics.resetWidth
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val columnGap = AgclioDesign.spacing.lg
        val half = (maxWidth - columnGap) / 2
        val hasReset = quotaMetrics.hasReset
        val horizontal = maxWidth >= labelWidth + percentWidth + resetWidth +
            gap * (if (hasReset) 3 else 2) + 48.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val secondaryColor = composerPanelSecondaryTextColor()
            rows.forEach { (title, entries) ->
                if (title.isNotBlank()) {
                    Text(title, style = resetStyle, color = secondaryColor)
                }
                val twoColumns = entries.size == 2 && entries.all { entry ->
                    (quotaMetrics.labelWidths[entry.window.label] ?: 0.dp) + gap +
                        (quotaMetrics.headlineWidths[entry.percent] ?: 0.dp) <= half &&
                        (quotaMetrics.resetWidths[entry.reset] ?: 0.dp) <= half
                }
                if (twoColumns) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(columnGap)) {
                        entries.forEach { entry ->
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(entry.window.label, style = labelStyle, color = secondaryColor)
                                    Text(entry.percent, style = headlineStyle, color = colors.onSurface)
                                }
                                ComposerQuotaTrack(entry.window, Modifier.fillMaxWidth())
                                if (entry.reset.isNotBlank()) {
                                    Text(entry.reset, style = resetStyle, color = secondaryColor)
                                }
                            }
                        }
                    }
                } else entries.forEach { entry ->
                    if (horizontal) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(entry.window.label, Modifier.width(labelWidth), style = labelStyle,
                                color = secondaryColor, maxLines = 1)
                            ComposerQuotaTrack(entry.window, Modifier.weight(1f))
                            Text(entry.percent, Modifier.width(percentWidth), style = valueStyle,
                                color = colors.onSurface, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            if (hasReset) {
                                Text(entry.reset, Modifier.width(resetWidth), style = resetStyle,
                                    color = secondaryColor, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            }
                        }
                    } else {
                        // Narrow screens and accessibility font sizes retain every value without clipping.
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.window.label, Modifier.weight(1f), style = labelStyle,
                                    color = secondaryColor)
                                Text(entry.percent, style = valueStyle, color = colors.onSurface)
                            }
                            ComposerQuotaTrack(entry.window, Modifier.fillMaxWidth())
                            if (entry.reset.isNotBlank()) {
                                Text(entry.reset, style = resetStyle, color = secondaryColor)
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
