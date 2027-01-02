package com.agclio.ui.chat

import com.agclio.theme.DsPopupTriggerState
import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlType
import androidx.compose.runtime.key
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsAction
import com.agclio.ui.designsystem.DsJoinedActionPair
import com.agclio.ui.designsystem.dsJoinedActionPairMinWidth
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.theme.QuotaGreen
import com.agclio.theme.QuotaRed
import com.agclio.theme.ThemeTokens
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import com.agclio.ui.components.openAgentSignInBrowser
import com.agclio.theme.AppMotion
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged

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
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsCompactPopoverMotion
import com.agclio.domain.model.QuotaWindowUi
import com.agclio.domain.model.AiModel
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.ModelBrandLogo
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalDensity
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.models.formatCleanCountdown
import com.agclio.ui.models.localizedQuotaWindowLabel
import com.agclio.domain.model.quotaPercentText
import com.agclio.ui.models.quotaLeftColor

private enum class PopoverExit { DISMISS, OPEN_PICKER }

@Composable
internal fun ComposerModelCardPopover(
    currentModel: AiModel,
    composerSpan: IntRange,
    anchor: IntRect,
    trigger: DsPopupTriggerState,
    quotaSections: PanelQuotas,
    accountBalance: ComposerBalanceUi? = null,
    balanceDeadline: Long,
    controlGroups: List<ComposerOptionGroup>,
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    var exit by remember { mutableStateOf<PopoverExit?>(null) }
    val context = LocalContext.current
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeInsets = WindowInsets.ime
    val topSafe = WindowInsets.statusBars.getTop(density)
    val scroll = rememberScrollState()
    var viewportHeight by remember { mutableIntStateOf(0) }
    var requestedImeHide by remember { mutableStateOf(false) }
    val availableHeight = (anchor.top - topSafe - with(density) { 8.dp.roundToPx() }).coerceAtLeast(0)
    val maxCardHeight = with(density) { 520.dp.roundToPx() }
    val latestKeyboard by rememberUpdatedState(keyboard)

    // Measure the real scroll content, not a guessed height based on the number of controls.
    // Read IME bottom in snapshotFlow so keyboard animations never recompose the model card.
    LaunchedEffect(imeInsets, density, scroll, availableHeight, maxCardHeight, viewportHeight, exit) {
        if (exit != null || requestedImeHide || viewportHeight <= 0) return@LaunchedEffect
        snapshotFlow { (imeInsets.getBottom(density) > 0) to scroll.maxValue }
            .distinctUntilChanged()
            .collect { (imeOpen, overflow) ->
                if (!requestedImeHide && imeOpen &&
                    overflow in 1 until Int.MAX_VALUE &&
                    minOf(viewportHeight.toLong() + overflow, maxCardHeight.toLong()) > availableHeight
                ) {
                    requestedImeHide = true
                    latestKeyboard?.hide()
                }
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
    val deliverExit: () -> Unit = {
        val action = exit
        onDismiss()
        when (action) {
            PopoverExit.OPEN_PICKER -> onOpenFullPicker()
            else -> Unit
        }
    }
    DsButtonAnchoredPopup(
        anchor = IntRect(left, anchor.top, right, anchor.bottom),
        motionAnchor = anchor,
        maxShadowInset = with(density) { minOf(left, windowWidth - right).toDp() }.coerceAtMost(com.agclio.ui.designsystem.DS_POPOVER_SHADOW_INSET),
        focusable = false, // Preserve the composer IME; outside taps are independent of focus.
        dismissOnOutsideTap = true,
        waitForFirstPlacement = true,
        popupTrigger = trigger,
        slideScrollState = scroll,
        fluidExpanded = exit == null,
        onFluidClosed = deliverExit,
        fluidRadius = AgclioDesign.radii.composer,
        onDismissRequest = {
            if (exit == null) {
                exit = PopoverExit.DISMISS
            }
        }
    ) {
        // The measured composer surface is the source of truth for the card width.
        DsCompactPopoverMotion(
            closing = exit != null,
            trigger = trigger,
            onClosed = deliverExit,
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
                    val sections = quotaSections
                    if (sections.isNotEmpty() || accountBalance != null) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (accountBalance != null) {
                                val balance = if (deadlinePassed(balanceDeadline)) {
                                    accountBalance.copy(totalText = null, isLow = false)
                                } else accountBalance
                                ComposerBalanceRow(balance, actionsEnabled = exit == null) { url ->
                                    if (exit == null && openAgentSignInBrowser(context, url)) {
                                        exit = PopoverExit.DISMISS
                                    }
                                }
                            }
                            if (sections.isNotEmpty()) {
                                ComposerQuotaRows(sections)
                            }
                        }
                        DsHairlineDivider(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                        )
                    }

                    if (controlGroups.isNotEmpty()) {
                        UnifiedControlsList(controlGroups, allowBooleanSwitch = false)
                        DsHairlineDivider(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                        )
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
                        val isUnlabeledPlaceholder = currentModel.id.isBlank() ||
                            (isInternalPlaceholderModelId(currentModel.id) &&
                                (currentModel.displayName.isBlank() || isInternalPlaceholderModelId(currentModel.displayName)))
                        ModelBrandLogo(
                            modelId = if (isUnlabeledPlaceholder) "" else currentModel.id,
                            displayName = if (isUnlabeledPlaceholder) "" else currentModel.displayName,
                            family = if (isUnlabeledPlaceholder) null else currentModel.family,
                            size = com.agclio.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor
                        )
                        val modelTitle = currentModel.displayName.ifBlank { currentModel.id }
                        val modelSubtitle = currentModel.id
                            .substringAfter('/')
                            .substringAfter(':')
                            .takeIf {
                                it.isNotBlank() &&
                                    !it.equals(modelTitle, ignoreCase = true) &&
                                    !isInternalPlaceholderModelId(it)
                            }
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
                }
            }
        }
    }
}

@Composable
private fun unifiedCardTitle(group: ComposerOptionGroup, keepDistinctTitle: Boolean = false): String {
    val title = group.title.trim()
    if (group.type == AgentControlType.READ_ONLY) return title
    if (keepDistinctTitle && title.isNotBlank()) return title
    if (title.contains("自定义") || title.contains("待同步") || title.contains("Custom", ignoreCase = true) || title.contains("Syncing", ignoreCase = true)) return title
    return when (group.category) {
        AgentControlCategory.MODE -> stringResource(R.string.composer_panel_mode)
        AgentControlCategory.PRESET -> stringResource(R.string.agent_control_preset)
        AgentControlCategory.REASONING -> stringResource(R.string.composer_panel_reasoning)
        AgentControlCategory.PERMISSION -> stringResource(R.string.composer_panel_permission)
        AgentControlCategory.SPEED -> stringResource(R.string.composer_panel_speed)
        else -> title
    }
}

@Composable
internal fun UnifiedControlsList(
    groups: List<ComposerOptionGroup>,
    allowBooleanSwitch: Boolean = true,
) {
    val categoryCounts = remember(groups) { groups.groupingBy { it.category }.eachCount() }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        groups.forEach { group ->
            key(group.id) {
                ControlBlock(
                    title = unifiedCardTitle(group, keepDistinctTitle = (categoryCounts[group.category] ?: 0) > 1),
                    options = group.options,
                    compactPermissionLabels = group.category == AgentControlCategory.PERMISSION,
                    thinkingToggle = group.thinkingToggle,
                    enabled = group.enabled,
                    type = group.type,
                    allowBooleanSwitch = allowBooleanSwitch,
                    status = composerControlStatus(group.transition, group.options),
                    unmatchedSelection = group.unmatchedSelection,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
internal fun composerPanelSecondaryTextColor(): Color {
    val colors = MaterialTheme.colorScheme
    return lerp(colors.onSurfaceVariant, colors.onSurface, if (com.agclio.theme.isAppInDarkTheme()) 0.62f else 0.64f)
}

internal fun isInternalPlaceholderModelId(id: String): Boolean =
    id.startsWith("MODEL_PLACEHOLDER_", ignoreCase = true) ||
        id.startsWith("PLACEHOLDER_", ignoreCase = true)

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
    val reset: String,
    val expired: Boolean,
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
private fun deadlinePassed(deadline: Long): Boolean {
    var expired by remember(deadline) { mutableStateOf(System.currentTimeMillis() >= deadline) }
    LaunchedEffect(deadline) {
        kotlinx.coroutines.delay((deadline - System.currentTimeMillis()).coerceAtLeast(0L))
        expired = true
    }
    return expired
}

@Composable
private fun ComposerQuotaRows(sections: PanelQuotas) {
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
        title to windows.map { (window, deadline) ->
            val remaining = quotaPercentText(window.remaining, oneDecimal = false)
            ComposerQuotaRow(window.copy(label = localizedQuotaWindowLabel(window.label)),
                remaining, formatCleanCountdown(window.resetIso, window.countdown), deadlinePassed(deadline))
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
        // Select one layout for the whole panel, not independently per quota group.
        // Mixed single/paired groups otherwise render full-width and half-width tracks together.
        val twoColumns = composerQuotaUsesTwoColumns(
            rows.map { it.second.size },
            allRows.all { entry ->
                (quotaMetrics.labelWidths[entry.window.label] ?: 0.dp) + gap +
                    (quotaMetrics.headlineWidths[entry.percent] ?: 0.dp) <= half &&
                    (quotaMetrics.resetWidths[entry.reset] ?: 0.dp) <= half
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val secondaryColor = composerPanelSecondaryTextColor()
            rows.forEach { (title, entries) ->
                if (title.isNotBlank()) {
                    Text(title, style = resetStyle, color = secondaryColor)
                }
                if (twoColumns) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(columnGap)) {
                        entries.forEach { entry ->
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(entry.window.label, style = labelStyle, color = secondaryColor)
                                    Text(if (entry.expired) "—" else entry.percent, style = headlineStyle, color = colors.onSurface)
                                }
                                ComposerQuotaTrack(entry.window, entry.expired, Modifier.fillMaxWidth())
                                if (entry.reset.isNotBlank()) {
                                    Text(if (entry.expired) "—" else entry.reset, style = resetStyle, color = secondaryColor)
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
                            ComposerQuotaTrack(entry.window, entry.expired, Modifier.weight(1f))
                            Text(if (entry.expired) "—" else entry.percent, Modifier.width(percentWidth), style = valueStyle,
                                color = colors.onSurface, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            if (hasReset) {
                                Text(if (entry.expired) "—" else entry.reset, Modifier.width(resetWidth), style = resetStyle,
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
                                Text(if (entry.expired) "—" else entry.percent, style = valueStyle, color = colors.onSurface)
                            }
                            ComposerQuotaTrack(entry.window, entry.expired, Modifier.fillMaxWidth())
                            if (entry.reset.isNotBlank()) {
                                Text(if (entry.expired) "—" else entry.reset, style = resetStyle, color = secondaryColor)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun composerQuotaUsesTwoColumns(groupSizes: List<Int>, allRowsFit: Boolean): Boolean =
    allRowsFit && groupSizes.any { it == 2 } && groupSizes.all { it == 0 || it == 2 }

@Composable
private fun ComposerQuotaTrack(window: QuotaWindowUi, expired: Boolean, modifier: Modifier) {
    Box(
        modifier = modifier.height(4.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    ) {
        if (!expired) Box(
            Modifier.fillMaxHeight().fillMaxWidth(window.remaining.coerceIn(0f, 1f))
                .clip(CircleShape).background(quotaLeftColor(window.remaining))
        )
    }
}
