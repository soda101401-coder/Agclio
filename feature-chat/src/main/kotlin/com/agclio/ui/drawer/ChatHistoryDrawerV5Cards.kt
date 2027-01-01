package com.agclio.ui.drawer

import com.agclio.ui.chat.conversationDisplayTitle
import com.agclio.data.session.meaningfulConversationTitle

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.pressScaleFeedback
import com.agclio.ui.chat.ChatAcpBrand
import com.agclio.ui.chat.acpBrand
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.BrandLogoSizes
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.agentLabelShimmer
import com.agclio.ui.components.label
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsFolderIcon
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val QUICK_CHATS_COLLAPSED_LIMIT = 3

/**
 * Tier 1 — Lightweight Status Shortcut Layer (zero height when empty, NO white DsGroupedCard).
 * - Running strip: thin tinted capsule with S01 [agentLabelShimmer] (no breathing dots).
 * - Pinned strip: compact horizontal scrollable pill chips.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatHistoryV5StatusTier(
    runTargets: List<DrawerRunTarget>,
    acpProviders: List<AcpProvider>,
    pinnedChats: List<Conversation>,
    isOpen: Boolean,
    colors: ColorScheme,
    onSelectConversation: (Conversation) -> Unit,
    onUnpinConversation: (String) -> Unit,
    modifier: Modifier = Modifier,
    showRunning: Boolean = true,
    prepareStopConversation: ((Conversation) -> (() -> Unit)?)? = null,
) {
    val runningIds = remember(runTargets) { runTargets.map { it.conversation.id }.toSet() }
    val nonRunningPinned = remember(pinnedChats, runningIds) {
        pinnedChats.filterNot { it.id in runningIds }
    }
    if ((!showRunning || runTargets.isEmpty()) && nonRunningPinned.isEmpty()) return

    val isDark = isAppInDarkTheme()
    var stopRequest by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    stopRequest?.let { (title, dispatch) ->
        com.agclio.ui.designsystem.DsConfirmDialog(
            title = stringResource(R.string.drawer_workbench_stop),
            message = stringResource(R.string.drawer_workbench_stop_message, title),
            confirmLabel = stringResource(R.string.drawer_workbench_stop),
            dismissLabel = stringResource(R.string.thread_history_cancel),
            destructive = true,
            onConfirm = { stopRequest = null; dispatch() },
            onDismiss = { stopRequest = null },
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showRunning && runTargets.isNotEmpty()) {
            val single = runTargets.singleOrNull()
            var popupExpanded by remember(isOpen, single != null) { mutableStateOf(false) }
            val waitingCount = runTargets.count { it.kind.needsUser }
            val workingCount = runTargets.size - waitingCount
            val waitingText = waitingCount.takeIf { it > 0 }?.let {
                pluralStringResource(R.plurals.drawer_sessions_need_you, it, it)
            }
            val workingText = workingCount.takeIf { it > 0 }?.let {
                pluralStringResource(R.plurals.drawer_sessions_working, it, it)
            }
            val summaryText = if (waitingText != null && workingText != null) {
                stringResource(R.string.drawer_sessions_summary, waitingText, workingText)
            } else {
                waitingText ?: workingText.orEmpty()
            }
            val accentColor = if (waitingCount > 0) AppColors.warning else colors.primary
            val stripBg = accentColor.copy(alpha = if (isDark) 0.16f else 0.09f)
            val interaction = remember { MutableInteractionSource() }

            Box(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressScaleFeedback(interaction, pressedScale = 0.985f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(stripBg)
                        .clickable(
                            interactionSource = interaction,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onClick = {
                                popupExpanded = !popupExpanded
                            },
                        )
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (single != null) {
                        HistoryV5AgentBadge(
                            brand = single.conversation.acpBrand(acpProviders),
                            native = single.conversation.agent,
                            size = BrandLogoSizes.Capsule,
                            fallbackIconSize = 16.dp,
                            tint = accentColor,
                        )
                    } else {
                        Icon(
                            imageVector = DsRoundedIcons.Runtime,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = if (single != null) {
                            single.conversation.meaningfulConversationTitle()
                                ?: single.conversation.subagentRole?.takeIf(String::isNotBlank)
                                ?: conversationDisplayTitle(single.conversation)
                        } else {
                            summaryText
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .agentLabelShimmer(
                                active = waitingCount == 0,
                                color = colors.onSurface,
                            ),
                    )
                    Text(
                        text = if (single != null) {
                            if (single.kind.needsUser) stringResource(R.string.drawer_session_needs_you)
                            else stringResource(R.string.drawer_running_session_view)
                        } else {
                            stringResource(R.string.chat_history_drawer_live_running)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = accentColor,
                        maxLines = 1,
                    )
                }

                DsAnchoredPopup(
                    expanded = popupExpanded && isOpen,
                    preferAbove = false,
                    onDismissRequest = { popupExpanded = false },
                ) {
                    runTargets.forEach { target ->
                        val conv = target.conversation
                        key(conv.id) {
                            DsActionItem(
                                leadingIcon = {
                                    HistoryV5AgentBadge(
                                        brand = conv.acpBrand(acpProviders),
                                        native = conv.agent,
                                        size = BrandLogoSizes.Menu,
                                        fallbackIconSize = 20.dp,
                                        tint = colors.onSurface,
                                    )
                                },
                                text = {
                                    Column {
                                        Text(
                                            text = conversationDisplayTitle(conv),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = stringResource(
                                                when (target.kind) {
                                                    DrawerRunKind.APPROVAL -> R.string.drawer_workbench_approval
                                                    DrawerRunKind.REPLY -> R.string.drawer_workbench_reply
                                                    DrawerRunKind.NEEDS_USER -> R.string.drawer_session_needs_you
                                                    DrawerRunKind.WORKING -> R.string.drawer_workbench_supplement
                                                }
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (target.kind.needsUser) AppColors.warning else colors.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = {
                                    popupExpanded = false
                                    onSelectConversation(conv)
                                },
                            )
                            if (!conv.readOnly && prepareStopConversation != null && (target.kind == DrawerRunKind.WORKING || conv.isRunning)) {
                                val displayTitle = conversationDisplayTitle(conv)
                                DsActionItem(
                                    text = { Text(stringResource(R.string.drawer_workbench_stop_named, displayTitle)) },
                                    destructive = true,
                                    onClick = {
                                        val dispatch = prepareStopConversation(conv)
                                        popupExpanded = false
                                        if (dispatch != null) stopRequest = displayTitle to dispatch
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (nonRunningPinned.isNotEmpty()) {
            val chipFill = if (isDark) {
                colors.surfaceContainerHigh.copy(alpha = 0.85f)
            } else {
                colors.surface.copy(alpha = 0.82f)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                nonRunningPinned.forEach { conv ->
                    val interaction = remember { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .widthIn(max = 200.dp)
                            .pressScaleFeedback(interaction, pressedScale = 0.95f)
                            .clip(CircleShape)
                            .background(chipFill)
                            .combinedClickable(
                                interactionSource = interaction,
                                indication = LocalIndication.current,
                                onClick = { onSelectConversation(conv) },
                                onLongClick = { onUnpinConversation(conv.id) },
                            )
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Pin,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = conversationDisplayTitle(conv),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Workspace headers and their expanded conversation rows sit directly on the drawer background.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatHistoryV5WorkspaceSection(
    workspaces: List<Pair<String, List<Conversation>>>,
    acpProviders: List<AcpProvider>,
    groupLabels: Map<String, String>,
    runningConversationIds: Set<String>,
    showAgentContext: Boolean,
    sectionTitle: String,
    colors: ColorScheme,
    onOpenWorkspace: (groupKey: String, label: String) -> Unit,
    onOpenProjectInstructions: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    mutedFolders: Boolean = false,
    sectionCollapsible: Boolean = false,
    sectionExpanded: Boolean = true,
    onToggleSectionExpanded: (() -> Unit)? = null,
    expandedWorkspaceKeys: Set<String> = emptySet(),
    onToggleWorkspaceExpand: ((String) -> Unit)? = null,
    subagentsByParent: Map<String, List<Conversation>> = emptyMap(),
    historyRow: (@Composable (VisibleChatTreeItem, Boolean) -> Unit)? = null,
) {
    if (workspaces.isEmpty()) return
    val clipboard = LocalClipboardManager.current
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (sectionCollapsible && onToggleSectionExpanded != null) {
                        Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable(role = Role.Button, onClick = onToggleSectionExpanded)
                    } else Modifier
                )
                .padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = sectionTitle,
                style = AgclioDesign.typography.sectionTitle,
                color = colors.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_history_drawer_workspace_count, workspaces.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant.copy(alpha = 0.75f),
                )
                if (sectionCollapsible) {
                    Icon(
                        imageVector = if (sectionExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant.copy(alpha = 0.65f),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        if (!sectionCollapsible || sectionExpanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
            ) {
                workspaces.forEachIndexed { index, (groupKey, chats) ->
                    if (index > 0) {
                        DsInsetDivider(startIndent = 56.dp)
                    }
                    val first = chats.first()
                    val label = groupLabels[groupKey] ?: historyWorkspaceLabel(groupKey, first)
                    val description = historyWorkspaceDescription(groupKey, first)
                    val localPath = groupKey.removePrefix("path:").takeIf { groupKey.startsWith("path:") && it.isNotBlank() }
                    val isLive = chats.any { it.id in runningConversationIds }
                    val isInlineAccordion = onToggleWorkspaceExpand != null && historyRow != null
                    val isExpanded = isInlineAccordion && groupKey in expandedWorkspaceKeys
                    val interaction = remember { MutableInteractionSource() }
                    val agentLabel = if (showAgentContext) {
                        historyV5WorkspaceAgentLabel(chats, acpProviders)
                    } else null
                    val subtitle = listOfNotNull(agentLabel, description.takeIf { it.isNotBlank() && it != label })
                        .joinToString(" · ")
                    key(groupKey) {
                        var actionsExpanded by remember { mutableStateOf(false) }
                        var pendingInstructions by remember { mutableStateOf<String?>(null) }
                        Box {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pressScaleFeedback(interaction, pressedScale = 0.99f)
                                    .combinedClickable(
                                        interactionSource = interaction,
                                        indication = LocalIndication.current,
                                        onClick = {
                                            if (isInlineAccordion) onToggleWorkspaceExpand?.invoke(groupKey)
                                            else onOpenWorkspace(groupKey, label)
                                        },
                                        onLongClick = { if (pendingInstructions == null) actionsExpanded = true },
                                    )
                                    .heightIn(min = 56.dp)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier.size(30.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    DsFolderIcon(size = 28.dp, muted = mutedFolders)
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = label,
                                        style = AgclioDesign.typography.rowTitle,
                                        fontWeight = if (mutedFolders) FontWeight.Medium else FontWeight.SemiBold,
                                        color = if (mutedFolders) colors.onSurfaceVariant else colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.agentLabelShimmer(active = isLive, color = colors.onSurface),
                                    )
                                    if (subtitle.isNotBlank()) {
                                        Text(
                                            text = subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = chats.size.toString(),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.onSurfaceVariant.copy(alpha = 0.8f),
                                    )
                                    Icon(
                                        imageVector = if (isExpanded) DsRoundedIcons.Down else DsRoundedIcons.Right,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant.copy(alpha = 0.55f),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                            DsAnchoredPopup(
                                expanded = actionsExpanded,
                                onDismissRequest = { actionsExpanded = false },
                                fitContent = true,
                                onClosed = {
                                    val path = pendingInstructions
                                    pendingInstructions = null
                                    path?.let { onOpenProjectInstructions?.invoke(it) }
                                },
                            ) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.project_context_copy_path)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Copy, contentDescription = null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) },
                                    onClick = {
                                        actionsExpanded = false
                                        clipboard.setText(AnnotatedString(description))
                                    },
                                )
                                if (localPath != null && onOpenProjectInstructions != null) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.project_context_title)) },
                                        leadingIcon = { Icon(DsRoundedIcons.File, contentDescription = null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) },
                                        onClick = {
                                            pendingInstructions = localPath
                                            actionsExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (isInlineAccordion && historyRow != null) {
                        DsExpandableContent(
                            expanded = isExpanded,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val tree = remember(chats, subagentsByParent) {
                                buildVisibleChatTree(chats, subagentsByParent, emptySet())
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 4.dp),
                            ) {
                                tree.forEach { item ->
                                    Box(modifier = Modifier.fillMaxWidth()) {
                                        historyRow(item, showAgentContext)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Tier 3 — Unassigned Leaf Chats sitting directly on canvas (NO white card).
 * Caps to 3 recent rows by default with a smooth inline expand/collapse toggle.
 */
@Composable
internal fun ChatHistoryV5QuickChatsHeader(
    count: Int,
    colors: ColorScheme,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.chat_history_drawer_quick_chats),
                style = AgclioDesign.typography.sectionTitle,
                color = colors.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.chat_history_drawer_no_workspace),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.65f),
            )
        }
        Text(
            text = stringResource(R.string.chat_history_drawer_quick_chat_count, count),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant.copy(alpha = 0.75f),
        )
    }
}

@Composable
internal fun ChatHistoryV5QuickChatsToggle(
    expanded: Boolean,
    hiddenCount: Int,
    colors: ColorScheme,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pressScaleFeedback(interaction, pressedScale = 0.97f)
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onToggle,
            )
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (expanded) {
                stringResource(R.string.chat_history_drawer_quick_chats_less)
            } else {
                stringResource(R.string.chat_history_drawer_quick_chats_more, hiddenCount)
            },
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurfaceVariant,
        )
        Icon(
            imageVector = if (expanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
    }
}

internal fun quickChatCollapsedLimit(): Int = QUICK_CHATS_COLLAPSED_LIMIT


@Composable
internal fun HistoryV5AgentBadge(
    brand: ChatAcpBrand?,
    native: AgentKind?,
    size: Dp,
    fallbackIconSize: Dp,
    tint: Color,
) {
    when {
        brand != null -> AcpAgentIcon(
            registryId = brand.registryId,
            name = brand.name,
            iconUrl = brand.iconUrl,
            containerSize = size,
            iconSize = size,
            showContainer = false,
        )
        native != null -> AgentBrandLogo(native, size = size, tone = BrandLogoTone.BrandColor, tint = tint)
        else -> Icon(DsRoundedIcons.Runtime, null, tint = tint, modifier = Modifier.size(fallbackIconSize))
    }
}

internal fun historyV5WorkspaceAgentLabel(
    chats: List<Conversation>,
    acpProviders: List<AcpProvider>,
): String? = chats.asSequence().map { chat ->
    val brand = chat.acpBrand(acpProviders)
    val id = chat.acpProvider?.takeIf { brand != null }
    (id ?: chat.agent.name) to (brand?.name ?: chat.agent.label())
}.distinctBy { it.first }.take(2).toList().singleOrNull()?.second
