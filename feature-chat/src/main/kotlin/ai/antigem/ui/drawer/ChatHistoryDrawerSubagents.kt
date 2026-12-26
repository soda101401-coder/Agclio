package ai.antigem.ui.drawer

import androidx.activity.compose.BackHandler

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalConfiguration
import java.text.NumberFormat

@Composable
internal fun HistorySubagentCountButton(count: Int, onClick: () -> Unit) {
    val label = stringResource(R.string.chat_history_drawer_subagents_count, count)
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale, count) { NumberFormat.getIntegerInstance(locale).format(count) }
    val surface = RoundedCornerShape(AgclioDesign.radii.sm)
    Row(
        modifier = Modifier
            .widthIn(min = AgclioDesign.sizes.touchTarget)
            .heightIn(min = AgclioDesign.sizes.touchTarget)
            .clip(surface)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = AgclioDesign.spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(DsRoundedIcons.List, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(AgclioDesign.iconSizes.sm))
        Text(
            number,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistorySubagentSheet(
    parent: Conversation,
    byParent: Map<String, List<Conversation>>,
    runStates: ai.antigem.data.session.SessionRunDirectory,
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
    DsBottomSheet(onDismiss = onDismiss) {
        BackHandler(enabled = resolved.size > 1, onBack = onBackOneLevel)
        DsSheetHeader(
            title = stringResource(R.string.chat_history_drawer_subagents_count, children.size),
            subtitle = currentParent?.title,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
            leading = if (resolved.size > 1) {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Back,
                        label = stringResource(R.string.chat_history_drawer_back_to_chats),
                        onClick = onBackOneLevel,
                    )
                }
            } else null,
        )
        DsMorphingContent(
            targetState = resolved,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to -> to.size.compareTo(from.size) },
            contentKey = { it.last() },
            label = "history_subagent_lineage",
        ) { shown ->
            scrollState.SaveableStateProvider(shown.last()) {
                DsSheetScrollColumn(
                    modifier = Modifier.dsSheetHeightCap(0.72f),
                    contentPadding = PaddingValues(
                        start = AgclioDesign.spacing.md, end = AgclioDesign.spacing.md,
                        bottom = AgclioDesign.spacing.lg,
                    ),
                ) {
                    byParent[shown.last()].orEmpty().forEach { child ->
                        val readOnlyChild = child.id.isBlank()
                        val descendants = if (child.id in shown || readOnlyChild) emptyList()
                            else byParent[child.id].orEmpty()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            val rowModifier = Modifier.weight(1f)
                                .heightIn(min = AgclioDesign.sizes.touchTarget)
                                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            HistorySubagentSummary(
                                child,
                                runStates[child],
                                isHubOnline,
                                if (readOnlyChild) rowModifier else rowModifier.clickable(role = Role.Button) {
                                    if (shown == resolved) onOpenConversation(child)
                                },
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
    modifier: Modifier = Modifier,
) {
    val observed = snapshot?.takeIf { it.conversationId == child.id && it.agent == child.agent }
    val phase = observed?.phase
    val status = when {
        phase == AgentRunPhase.WAITING_APPROVAL -> R.string.agclio_chat_shell_pending_confirmation
        phase == AgentRunPhase.WAITING_INPUT -> R.string.chat_history_drawer_child_waiting_reply
        phase == AgentRunPhase.COMPLETED && observed?.terminalConfirmed == true -> R.string.chat_history_drawer_child_completed
        child.isWorkingEffective(phase, isHubOnline) -> R.string.agclio_execution_state_running
        else -> null
    }
    Row(
        modifier.padding(AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(AgclioDesign.iconSizes.lg), contentAlignment = Alignment.Center) {
            HistoryConversationLogo(child)
        }
        Column(Modifier.weight(1f)) {
            Text(
                child.subagentRole?.takeIf(String::isNotBlank) ?: child.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (child.id.isBlank()) {
                Text(
                    stringResource(R.string.chat_history_drawer_child_no_session),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (child.updatedAt > 0L) {
                Text(
                    historyDate(child.updatedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        status?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}
