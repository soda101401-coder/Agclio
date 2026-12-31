package com.agclio.ui.drawer

import com.agclio.ui.chat.conversationDisplayTitle

import androidx.activity.compose.BackHandler

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.theme.chatContentColors
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.NumberFormat

@Composable
internal fun HistorySubagentCountButton(count: Int, onClick: () -> Unit) {
    val label = stringResource(R.string.chat_history_drawer_subagents_count, count)
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale, count) { NumberFormat.getIntegerInstance(locale).format(count) }
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .widthIn(min = AgclioDesign.sizes.touchTarget)
            .heightIn(min = AgclioDesign.sizes.touchTarget)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = AgclioDesign.spacing.xs),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .height(26.dp)
                .clip(CircleShape)
                .background(scheme.onSurface.copy(alpha = AgclioDesign.alpha.subtleBg))
                .padding(start = 8.dp, end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = DsRoundedIcons.Branch,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = number,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(11.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistorySubagentSheet(
    parent: Conversation,
    byParent: Map<String, List<Conversation>>,
    runStates: com.agclio.data.session.SessionRunDirectory,
    isHubOnline: Boolean,
    onDismiss: () -> Unit,
    onOpenConversation: (Conversation) -> Unit,
) {
    var lineage by remember(parent.id) { mutableStateOf(listOf(parent.id)) }
    val resolved = buildList {
        add(parent.id)
        for (childId in lineage.drop(1)) {
            if (byParent[last()].orEmpty().none { it.id == childId }) break
            add(childId)
        }
    }
    val currentId = resolved.last()
    val currentParent = if (resolved.size == 1) parent else byParent[resolved[resolved.lastIndex - 1]]
        .orEmpty().firstOrNull { it.id == currentId }
    val children = byParent[currentId].orEmpty()
    LaunchedEffect(resolved) {
        if (resolved != lineage) lineage = resolved
    }
    val scrollState = rememberSaveableStateHolder()
    val onBackOneLevel: () -> Unit = { lineage = resolved.dropLast(1) }

    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_history_drawer_subagents_count, children.size),
        subtitle = currentParent?.let { conversationDisplayTitle(it) },
        leading = if (resolved.size > 1) {
            {
                DsIconButton(
                    icon = DsRoundedIcons.Back,
                    label = stringResource(R.string.chat_history_drawer_back_to_chats),
                    onClick = onBackOneLevel,
                )
            }
        } else null,
    ) {
        BackHandler(enabled = resolved.size > 1, onBack = onBackOneLevel)
        DsMorphingContent(
            targetState = resolved,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to -> to.size.compareTo(from.size) },
            contentKey = { it.last() },
            label = "history_subagent_lineage",
        ) { shown ->
            scrollState.SaveableStateProvider(shown.last()) {
                val visibleChildren = byParent[shown.last()].orEmpty()
                DsSheetScrollColumn(
                    modifier = Modifier.dsSheetHeightCap(0.68f),
                    contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
                ) {
                    visibleChildren.forEachIndexed { idx, child ->
                        if (idx > 0) DsSheetDivider()
                        val readOnlyChild = child.id.isBlank()
                        val descendants = if (child.id in shown || readOnlyChild) emptyList()
                            else byParent[child.id].orEmpty()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HistorySubagentSummary(
                                child = child,
                                snapshot = runStates[child],
                                isHubOnline = isHubOnline,
                                showChevron = !readOnlyChild && descendants.isEmpty(),
                                onClick = if (readOnlyChild) null else {
                                    { if (shown == resolved) onOpenConversation(child) }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            if (descendants.isNotEmpty()) {
                                HistorySubagentCountButton(descendants.size) {
                                    if (shown == resolved) lineage = shown + child.id
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistorySubagentSummary(
    child: Conversation,
    snapshot: AgentRunSnapshot?,
    isHubOnline: Boolean,
    showChevron: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val chatColors = chatContentColors()
    val observed = snapshot?.takeIf { it.conversationId == child.id && it.agent == child.agent }
    val phase = observed?.phase
    val isRunning = child.isWorkingEffective(phase, isHubOnline) &&
        phase != AgentRunPhase.WAITING_APPROVAL &&
        phase != AgentRunPhase.WAITING_INPUT
    val statusRes = when {
        phase == AgentRunPhase.WAITING_APPROVAL -> R.string.agclio_chat_shell_pending_confirmation
        phase == AgentRunPhase.WAITING_INPUT -> R.string.chat_history_drawer_child_waiting_reply
        phase == AgentRunPhase.COMPLETED && observed?.terminalConfirmed == true -> R.string.chat_history_drawer_child_completed
        isRunning -> R.string.agclio_execution_state_running
        else -> null
    }
    val statusColor = when {
        phase == AgentRunPhase.WAITING_APPROVAL || phase == AgentRunPhase.WAITING_INPUT -> chatColors.warning
        phase == AgentRunPhase.COMPLETED && observed?.terminalConfirmed == true -> chatColors.success
        isRunning -> chatColors.activity
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val subtitle = when {
        child.id.isBlank() -> stringResource(R.string.chat_history_drawer_child_no_session)
        child.updatedAt > 0L -> historyDate(child.updatedAt)
        else -> null
    }

    DsSheetActionRow(
        title = child.subagentRole?.takeIf(String::isNotBlank) ?: conversationDisplayTitle(child),
        subtitle = subtitle,
        onClick = onClick,
        showChevron = showChevron,
        modifier = modifier,
        leading = { HistoryConversationLogo(child) },
        trailing = if (isRunning || statusRes != null) {
            {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(statusColor.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = if (isRunning) 4.dp else 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (isRunning) {
                        DsActivityIndicator(
                            diameter = 12.dp,
                            color = statusColor,
                            delayMillis = 0,
                        )
                    }
                    statusRes?.let {
                        Text(
                            text = stringResource(it),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = statusColor,
                            maxLines = 1,
                        )
                    }
                }
            }
        } else null,
    )
}
