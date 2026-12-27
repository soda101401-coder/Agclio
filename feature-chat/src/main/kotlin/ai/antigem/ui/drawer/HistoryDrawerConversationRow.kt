package ai.antigem.ui.drawer

import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionRunDirectory
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.Conversation
import androidx.compose.runtime.Composable

@Composable
internal fun HistoryDrawerConversationRow(
    item: VisibleChatTreeItem,
    showAgentLogo: Boolean,
    currentConversationId: String?,
    selectedAncestors: List<String>,
    runStates: SessionRunDirectory,
    openCodeChildWaits: Map<String, AgentRunPhase>,
    hubOnline: Boolean,
    pinnedIds: Set<String>,
    providerCapabilities: Map<ProviderId, ProviderCapabilities>,
    currentProviderCapabilities: ((Conversation) -> ProviderCapabilities?)?,
    canForkAcp: (String) -> Boolean,
    showHistoryTime: Boolean,
    onOpenSubagents: (String) -> Unit,
    onSelectConversation: (String) -> Unit,
    onForkConversation: (String) -> Unit,
    onHandoffConversation: (Conversation) -> Unit,
    onRequestDelete: (Conversation) -> Unit,
    onTogglePinConversation: ((String, Boolean) -> Unit)?,
    claudeActions: ClaudeDrawerActions?,
    onInlineApprove: ((Conversation, (Boolean) -> Unit) -> Unit)?,
    onInlineDeny: ((Conversation, (Boolean) -> Unit) -> Unit)?,
    prepareStopConversation: ((Conversation) -> (() -> Unit)?)?,
) {
    val conv = item.conv
    val isSelected = conv.id == currentConversationId || conv.id in selectedAncestors
    val rawPhase = runStates[conv]
        ?.phase
    val phase = rawPhase?.takeUnless { it == AgentRunPhase.IDLE }
    val childWait = if (!conv.paseo && conv.acpProvider == null &&
        conv.agent == AgentKind.OPENCODE && conv.parentConversationId != null
    ) openCodeChildWaits[conv.id] else null
    val isNeedsYou = conv.isNeedsYou(rawPhase, childWait)
    val isActivelyRunning = conv.isWorkingEffective(phase, hubOnline)
    val isScheduledOrBackground = phase == null && hubOnline &&
        !isActivelyRunning && (conv.notFullyIdle || conv.hasActivity)
    val effectivePinned = conv.isPinnedEffective(pinnedIds)
    val menuCaps = resolveConversationMenuCapabilities(
        conv = conv,
        capabilities = if (currentProviderCapabilities != null) {
            currentProviderCapabilities(conv)
        } else providerCapabilities[conv.toProviderId()],
        canForkAcp = canForkAcp,
    )

    ChatHistoryItemRow(
        conv = conv,
        showAgentLogo = showAgentLogo,
        isSelected = isSelected,
        isActivelyRunning = isActivelyRunning,
        isScheduledOrBackground = isScheduledOrBackground,
        showHistoryTime = showHistoryTime,
        subagentCount = item.subagents.size,
        isSubagent = item.depth > 0,
        onOpenSubagents = { onOpenSubagents(conv.id) },
        onSelectConversation = {
            onSelectConversation(conv.id)
        },
        onForkConversation = onForkConversation,
        onHandoffConversation = onHandoffConversation,
        canFork = menuCaps.canFork,
        canRename = menuCaps.canRename,
        canArchive = menuCaps.canArchive,
        canDelete = menuCaps.canDelete,
        onRequestDelete = onRequestDelete,
        isPinned = item.depth == 0 && effectivePinned,
        onTogglePin = if (item.depth == 0) {
            {
                val nextPinned = !effectivePinned
                ai.antigem.data.preferences.PinnedChats.setPinned(conv.id, nextPinned)
                onTogglePinConversation?.invoke(conv.id, nextPinned)
            }
        } else null,
        claudeActions = claudeActions,
        isNeedsYou = isNeedsYou,
        onInlineApprove = onInlineApprove,
        onInlineDeny = onInlineDeny,
        prepareStopConversation = prepareStopConversation,
    )
}
