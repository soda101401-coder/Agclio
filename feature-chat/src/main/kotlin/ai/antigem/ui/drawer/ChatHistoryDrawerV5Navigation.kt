package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Bottom-Left Liquid Engine Capsule:
 * - Tap opens M05 [DsAnchoredPopup] above the capsule to pick any engine
 * - Horizontal drag glides left/right across [filterAgents] with spring rebound & haptic feedback
 */
@Composable
internal fun ChatHistoryV5BottomEnginePill(
    filterAgents: List<HistoryDrawerAgentFilter?>,
    selectedAgent: HistoryDrawerAgentFilter?,
    conversationCounts: Map<HistoryDrawerAgentFilter?, Int>,
    card: Color,
    isOpen: Boolean,
    onSelectAgent: (HistoryDrawerAgentFilter?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val allLabel = stringResource(R.string.settings_all_agents)
    val currentLabel = selectedAgent?.label ?: allLabel
    val colors = MaterialTheme.colorScheme
    val glass = dsMaterialHasBackdrop()
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val reducedMotion = AgclioDesign.reducedMotion
    val swipeThresholdPx = remember(density) { with(density) { 28.dp.toPx() } }
    val maxOffsetPx = remember(density) { with(density) { 24.dp.toPx() } }
    val dragOffset = remember { Animatable(0f) }
    var popupExpanded by remember(isOpen) { mutableStateOf(false) }

    val latestFilterAgents by rememberUpdatedState(filterAgents)
    val latestSelected by rememberUpdatedState(selectedAgent)
    val latestOnSelect by rememberUpdatedState(onSelectAgent)

    val pillInteraction = remember { MutableInteractionSource() }
    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .heightIn(min = AgclioDesign.sizes.topBarCircleButton)
                .graphicsLayer { translationX = if (reducedMotion) 0f else dragOffset.value }
                .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
                .then(
                    if (glass) Modifier.dsMaterialBackdrop(CircleShape, card, pressedScale = 1.03f)
                    else Modifier.pressScaleFeedback(pillInteraction)
                        .dsSubtleSpecularHighlight(CircleShape, enabled = true)
                )
                .pointerInput(layoutDirection) {
                    var totalDrag = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { totalDrag = 0f },
                        onHorizontalDrag = { change, dragAmount ->
                            if (latestFilterAgents.size <= 1) return@detectHorizontalDragGestures
                            change.consume()
                            totalDrag += dragAmount
                            val damped = (totalDrag * 0.42f).coerceIn(-maxOffsetPx, maxOffsetPx)
                            scope.launch { dragOffset.snapTo(damped) }
                        },
                        onDragCancel = {
                            scope.launch {
                                dragOffset.animateTo(0f, AppMotion.Springs.snappy(reducedMotion))
                            }
                        },
                        onDragEnd = {
                            val list = latestFilterAgents
                            val idx = list.indexOf(latestSelected).coerceAtLeast(0)
                            if (abs(totalDrag) >= swipeThresholdPx && list.size > 1) {
                                val forward = (totalDrag < 0f) == (layoutDirection == LayoutDirection.Ltr)
                                val target = if (forward) {
                                    (idx + 1).coerceAtMost(list.lastIndex)
                                } else {
                                    (idx - 1).coerceAtLeast(0)
                                }
                                if (target != idx) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    latestOnSelect(list[target])
                                }
                            }
                            scope.launch {
                                dragOffset.animateTo(0f, AppMotion.Springs.snappy(reducedMotion))
                            }
                        },
                    )
                }
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .background(if (glass) Color.Transparent else dsMaterialCardColor(card))
                .clickable(
                    interactionSource = pillInteraction,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = { popupExpanded = !popupExpanded },
                ),
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HistoryV5AgentBadge(
                    brand = selectedAgent?.acpBrand,
                    native = selectedAgent?.native,
                    size = BrandLogoSizes.Capsule,
                    fallbackIconSize = 18.dp,
                    tint = colors.onSurface,
                )
                DsRollingText(
                    text = currentLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                )
                if (filterAgents.size > 1) {
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = stringResource(R.string.chat_history_drawer_switch_engine),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }

        DsAnchoredPopup(
            expanded = popupExpanded && isOpen,
            preferAbove = true,
            maxMenuWidth = 260.dp,
            onDismissRequest = { popupExpanded = false },
        ) {
            filterAgents.forEach { agent ->
                val isSelected = agent == selectedAgent
                val label = agent?.label ?: allLabel
                val count = conversationCounts[agent] ?: 0
                key(agent?.acpProviderId ?: agent?.native?.name ?: "ALL") {
                    DsActionItem(
                        selected = isSelected,
                        leadingIcon = {
                            HistoryV5AgentBadge(
                                brand = agent?.acpBrand,
                                native = agent?.native,
                                size = BrandLogoSizes.Menu,
                                fallbackIconSize = 20.dp,
                                tint = colors.onSurface,
                            )
                        },
                        text = {
                            Column {
                                Text(
                                    text = label,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = stringResource(R.string.chat_history_drawer_conversation_count, count),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = DsRoundedIcons.Check,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else null,
                        onClick = {
                            popupExpanded = false
                            onSelectAgent(agent)
                        },
                    )
                }
            }
        }
    }
}

/** Symmetrical Level-2 Workspace Detail header + quick scoped action pills. */
@Composable
internal fun ChatHistoryV5WorkspaceDetailHeader(
    title: String,
    subtitle: String,
    showArchived: Boolean,
    card: Color,
    colors: ColorScheme,
    onBack: () -> Unit,
    onToggleShowArchived: () -> Unit,
    onTerminal: () -> Unit,
    onFiles: (() -> Unit)?,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val buttonSize = AgclioDesign.sizes.topBarCircleButton
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = buttonSize + 4.dp),
        ) {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.chat_history_drawer_back_to_workspaces),
                containerColor = card,
                separatedSurface = true,
                contentColor = colors.onSurface,
                onClick = onBack,
                modifier = Modifier.align(Alignment.CenterStart),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = buttonSize + 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            DsCircleIconButton(
                icon = if (showArchived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                contentDescription = stringResource(
                    if (showArchived) R.string.chat_history_drawer_back_to_chats
                    else R.string.chat_history_drawer_archive_short
                ),
                containerColor = if (showArchived) dsSoftSelectedFill() else card,
                separatedSurface = !showArchived,
                contentColor = if (showArchived) colors.primary else colors.onSurface,
                onClick = onToggleShowArchived,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WorkspaceDetailQuickPill(
                icon = DsRoundedIcons.Terminal,
                label = stringResource(R.string.settings_section_terminal_title),
                card = card,
                colors = colors,
                onClick = onTerminal,
            )
            onFiles?.let { openFiles ->
                WorkspaceDetailQuickPill(
                    icon = DsRoundedIcons.Folder,
                    label = stringResource(R.string.chat_history_drawer_files),
                    card = card,
                    colors = colors,
                    onClick = openFiles,
                )
            }
            WorkspaceDetailQuickPill(
                icon = DsRoundedIcons.Edit,
                label = stringResource(R.string.chat_history_drawer_new_chat_short),
                card = card,
                colors = colors,
                onClick = onNewChat,
            )
        }
    }
}

@Composable
private fun WorkspaceDetailQuickPill(
    icon: ImageVector,
    label: String,
    card: Color,
    colors: ColorScheme,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .pressScaleFeedback(interaction, pressedScale = 0.95f)
            .clip(CircleShape)
            .background(card)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.onSurface,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            maxLines = 1,
        )
    }
}
