package com.agclio.ui.drawer

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.chatContentColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.pressScaleFeedback
import com.agclio.ui.components.agentLabelShimmer
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsObjectItemMotion
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
private fun agentViewSectionTitle(section: AgentViewSection): String {
    val isZh = LocalConfiguration.current.locales[0]?.language == "zh"
    return when (section) {
        AgentViewSection.PINNED -> stringResource(R.string.upgrade_201_chat_pinned)
        AgentViewSection.NEEDS_YOU -> stringResource(R.string.drawer_session_needs_you)
        AgentViewSection.WORKING -> stringResource(R.string.shared_tools_working)
        AgentViewSection.UNREAD -> if (isZh) "未读" else "Unread"
        AgentViewSection.RECENT -> stringResource(R.string.chat_history_drawer_tab_recent)
        AgentViewSection.OLDER -> if (isZh) "更早" else "Older"
    }
}

@Composable
private fun agentViewSectionAccent(section: AgentViewSection, colors: ColorScheme): Color = when (section) {
    AgentViewSection.NEEDS_YOU -> chatContentColors().warning
    AgentViewSection.WORKING -> chatContentColors().activity
    AgentViewSection.UNREAD -> colors.primary
    AgentViewSection.PINNED,
    AgentViewSection.RECENT,
    AgentViewSection.OLDER,
    -> colors.onSurfaceVariant
}

internal data class AgentViewRenderSection(
    val group: AgentViewSectionGroup,
    val day: HistoryRecentDay?,
    val visibleTree: List<VisibleChatTreeItem>,
)

internal fun buildAgentViewRenderSections(
    sections: List<AgentViewSectionGroup>,
    subagentsByParent: Map<String, List<Conversation>>,
): List<AgentViewRenderSection> {
    val ordinary = sections
        .filter { it.section == AgentViewSection.RECENT || it.section == AgentViewSection.OLDER }
        .flatMap { it.conversations }
    val now = java.time.Instant.now()
    val zone = java.time.ZoneId.systemDefault()
    val byDay = ordinary.groupBy { historyRecentDay(it.updatedAt, now, zone) }
    return buildList {
        sections
            .filterNot { it.section == AgentViewSection.RECENT || it.section == AgentViewSection.OLDER }
            .forEach { group ->
                val tree = buildVisibleChatTree(group.conversations, subagentsByParent, emptySet())
                if (tree.isNotEmpty()) {
                    add(AgentViewRenderSection(group = group, day = null, visibleTree = tree))
                }
            }
        HistoryRecentDay.entries.forEach { day ->
            val conversations = byDay[day].orEmpty()
            if (conversations.isNotEmpty()) {
                val tree = buildVisibleChatTree(conversations, subagentsByParent, emptySet())
                if (tree.isNotEmpty()) {
                    add(
                        AgentViewRenderSection(
                            group = AgentViewSectionGroup(AgentViewSection.RECENT, conversations),
                            day = day,
                            visibleTree = tree,
                        )
                    )
                }
            }
        }
    }
}

/** Renders the 1.6.0 Agent View 6-section priority list (Pinned -> Needs you -> Working -> Unread -> Recent -> Older). */
internal fun LazyListScope.agentViewSectionsContent(
    renderSections: List<AgentViewRenderSection>,
    showAgentLogo: Boolean,
    colors: ColorScheme,
    historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit,
) {
    renderSections.forEach { section ->
        agentViewSectionContent(section.group, section.day, section.visibleTree, showAgentLogo, colors, historyRow)
    }
}

private fun LazyListScope.agentViewSectionContent(
    group: AgentViewSectionGroup,
    day: HistoryRecentDay?,
    visibleTree: List<VisibleChatTreeItem>,
    showAgentLogo: Boolean,
    colors: ColorScheme,
    historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit,
) {
    if (visibleTree.isEmpty()) return

    val sectionKey = day?.name ?: group.section.name
    item(
        key = "agent-view-header-$sectionKey",
        contentType = "agent_view_section_header",
    ) {
        val accent = agentViewSectionAccent(group.section, colors)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (group.section == AgentViewSection.NEEDS_YOU) {
                Icon(
                    imageVector = DsRoundedIcons.Warning,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(12.dp),
                )
            } else if (group.section == AgentViewSection.UNREAD) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(accent, CircleShape)
                )
            } else if (group.section == AgentViewSection.PINNED) {
                Icon(
                    imageVector = DsRoundedIcons.Pin,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(12.dp),
                )
            }
            val isWorkingSection = group.section == AgentViewSection.WORKING
            Text(
                text = if (day == null) agentViewSectionTitle(group.section) else stringResource(day.titleRes),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (isWorkingSection) {
                    Modifier.agentLabelShimmer(active = !AgclioDesign.reducedMotion, color = accent)
                } else {
                    Modifier
                },
            )
            Text(
                text = group.conversations.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = accent.copy(alpha = 0.72f),
                maxLines = 1,
            )
        }
    }

    val lastIndex = visibleTree.lastIndex
    itemsIndexed(
        items = visibleTree,
        key = { _, item -> "agent-view-row-$sectionKey-${item.conv.id}" },
        contentType = { _, _ -> "history_row" },
    ) { index, item ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = if (index == lastIndex) 14.dp else 0.dp)
        ) {
            historyRow(item, showAgentLogo)
        }
    }
}

/** Projects / Workspaces tab content extracted from ChatHistoryDrawer to keep files compact. */
internal fun LazyListScope.projectsTabContent(
    page: HistoryDrawerPage,
    activeAgent: HistoryDrawerAgentFilter?,
    acpProviders: List<AcpProvider>,
    runningIds: Set<String>,
    colors: ColorScheme,
    searching: Boolean,
    expandedWorkspaceKeys: Set<String>,
    otherDirsExpanded: Boolean,
    quickChatsExpanded: Boolean,
    onOpenWorkspace: (String, String) -> Unit,
    onOpenProjectInstructions: ((String) -> Unit)?,
    onToggleWorkspaceExpand: (String) -> Unit,
    onToggleOtherDirsExpanded: () -> Unit,
    onToggleQuickChatsExpanded: () -> Unit,
    historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit,
) {
    val formalWorkspaces = page.formalWorkspaces
    val systemWorkspaces = page.systemWorkspaces
    if (formalWorkspaces.isNotEmpty()) {
        item("v5-workspaces-card") {
            val wsTitle = if (activeAgent == null) {
                stringResource(R.string.chat_history_drawer_workspaces)
            } else {
                "${activeAgent.label} · ${stringResource(R.string.chat_history_drawer_workspaces)}"
            }
            ChatHistoryV5WorkspaceSection(
                workspaces = formalWorkspaces,
                acpProviders = acpProviders,
                groupLabels = page.groupLabels,
                runningConversationIds = runningIds,
                showAgentContext = activeAgent == null,
                sectionTitle = wsTitle,
                colors = colors,
                onOpenWorkspace = onOpenWorkspace,
                onOpenProjectInstructions = onOpenProjectInstructions,
                mutedFolders = false,
                expandedWorkspaceKeys = expandedWorkspaceKeys,
                onToggleWorkspaceExpand = onToggleWorkspaceExpand,
                subagentsByParent = page.subagentsByParent,
                historyRow = historyRow,
            )
        }
    }
    if (systemWorkspaces.isNotEmpty()) {
        item("v6-system-workspaces-card") {
            ChatHistoryV5WorkspaceSection(
                workspaces = systemWorkspaces,
                acpProviders = acpProviders,
                groupLabels = page.groupLabels,
                runningConversationIds = runningIds,
                showAgentContext = activeAgent == null,
                sectionTitle = stringResource(R.string.chat_history_drawer_other_dirs),
                colors = colors,
                onOpenWorkspace = onOpenWorkspace,
                onOpenProjectInstructions = onOpenProjectInstructions,
                mutedFolders = false,
                sectionCollapsible = true,
                sectionExpanded = otherDirsExpanded,
                onToggleSectionExpanded = onToggleOtherDirsExpanded,
                expandedWorkspaceKeys = expandedWorkspaceKeys,
                onToggleWorkspaceExpand = onToggleWorkspaceExpand,
                subagentsByParent = page.subagentsByParent,
                historyRow = historyRow,
            )
        }
    }

    // Tier 3: Unassigned Quick Chats sitting directly on canvas (NO white card).
    if (page.quickChats.isNotEmpty()) {
        val limit = quickChatCollapsedLimit()
        val showAllQuick = quickChatsExpanded || searching || page.quickChats.size <= limit
        val quickTree = if (showAllQuick) page.quickVisibleTree else page.quickVisibleTree.take(limit)
        item("v5-quick-header") {
            ChatHistoryV5QuickChatsHeader(
                count = page.quickChats.size,
                colors = colors,
            )
        }
        itemsIndexed(quickTree, key = { _, item -> "leaf_${item.conv.id}" }) { index, item ->
            Column(dsObjectItemMotion().fillMaxWidth()) {
                if (index > 0) {
                    DsInsetDivider(startIndent = 36.dp)
                }
                historyRow(item, activeAgent == null)
            }
        }
        if (!searching && page.quickChats.size > limit) {
            item("v5-quick-toggle") {
                ChatHistoryV5QuickChatsToggle(
                    expanded = quickChatsExpanded,
                    hiddenCount = page.quickChats.size - limit,
                    colors = colors,
                    onToggle = onToggleQuickChatsExpanded,
                )
            }
        }
    }
}

/**
 * Compact inline progress digest (`waitingSummary` / `latestDigest`) and subagent / background task
 * indicator shown beneath the conversation title on active or Needs you rows.
 */
@Composable
internal fun AgentViewRowSubtitle(
    conv: Conversation,
    isNeedsYou: Boolean,
    isActivelyRunning: Boolean,
    isScheduledOrBackground: Boolean,
    modifier: Modifier = Modifier,
) {
    val previewText = when {
        isNeedsYou -> conv.waitingSummary?.takeIf { it.isNotBlank() }
            ?: conv.latestDigest?.takeIf { it.isNotBlank() }
            ?: conv.runSummary?.takeIf { it.isNotBlank() }
        isActivelyRunning || isScheduledOrBackground -> conv.latestDigest?.takeIf { it.isNotBlank() }
            ?: conv.runSummary?.takeIf { it.isNotBlank() }
        else -> null
    }
    val hasBackgroundActivity = conv.hasRunningSubagents || conv.hasActiveChildren || conv.backgroundTaskCount > 0
    if (previewText == null && !hasBackgroundActivity) return

    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (hasBackgroundActivity) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.onSurface.copy(alpha = if (isAppInDarkTheme()) 0.10f else 0.06f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Branch,
                    contentDescription = stringResource(R.string.agclio_subagent_sheet_title),
                    tint = if (conv.hasRunningSubagents || conv.hasActiveChildren) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(10.dp),
                )
                if (conv.backgroundTaskCount > 0) {
                    Text(
                        text = conv.backgroundTaskCount.toString(),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        if (previewText != null) {
            Text(
                text = previewText.trim().replace('\n', ' '),
                style = MaterialTheme.typography.labelSmall,
                color = if (isNeedsYou && !conv.waitingSummary.isNullOrBlank()) {
                    AppColors.warning
                } else {
                    colors.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private val NON_INLINE_APPROVABLE_INTERACTIONS = setOf("ask_question", "elicitation", "deploy")

/**
 * Compact iOS-aligned inline Approve / Deny action pills for Needs you rows with a pending waitingStepIndex.
 */
@Composable
internal fun AgentViewInlineApprovalBar(
    conv: Conversation,
    onApprove: ((Conversation, (Boolean) -> Unit) -> Unit)?,
    onDeny: ((Conversation, (Boolean) -> Unit) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (
        conv.waitingStepIndex == null ||
        conv.waitingInteractionType?.lowercase() in NON_INLINE_APPROVABLE_INTERACTIONS ||
        (onApprove == null && onDeny == null)
    ) return

    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    var submitted by remember(conv.id, conv.waitingStepIndex) { mutableStateOf(false) }

    Row(
        modifier = modifier.padding(top = 6.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onApprove != null) {
            val approveInteraction = remember { MutableInteractionSource() }
            val approveFill = AppColors.success.copy(alpha = if (isDark) 0.22f else 0.14f)
            Row(
                modifier = Modifier
                    .pressScaleFeedback(approveInteraction, pressedScale = 0.95f)
                    .clip(CircleShape)
                    .background(approveFill)
                    .clickable(
                        enabled = !submitted,
                        interactionSource = approveInteraction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = {
                            submitted = true
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onApprove(conv) { ok -> if (!ok) submitted = false }
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Check,
                    contentDescription = null,
                    tint = AppColors.success,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = stringResource(R.string.agclio_agy_permissions_allow),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.success,
                    maxLines = 1,
                )
            }
        }
        if (onDeny != null) {
            val denyInteraction = remember { MutableInteractionSource() }
            val denyFill = AppColors.danger.copy(alpha = if (isDark) 0.20f else 0.12f)
            Row(
                modifier = Modifier
                    .pressScaleFeedback(denyInteraction, pressedScale = 0.95f)
                    .clip(CircleShape)
                    .background(denyFill)
                    .clickable(
                        enabled = !submitted,
                        interactionSource = denyInteraction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = {
                            submitted = true
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onDeny(conv) { ok -> if (!ok) submitted = false }
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Close,
                    contentDescription = null,
                    tint = AppColors.danger,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = stringResource(R.string.agclio_agy_permissions_deny),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.danger,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.width(2.dp))
    }
}

/** Flat thread list used for archived view and search results. */
internal fun LazyListScope.flatChatsCardContent(
    visibleTree: List<VisibleChatTreeItem>,
    showAgentLogo: Boolean,
    historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit,
) {
    val lastIndex = visibleTree.lastIndex
    itemsIndexed(
        items = visibleTree,
        key = { _, item -> "flat-chat-row-${item.conv.id}" },
        contentType = { _, _ -> "history_row" },
    ) { index, item ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = if (index == lastIndex) 16.dp else 0.dp)
        ) {
            historyRow(item, showAgentLogo)
        }
    }
}
