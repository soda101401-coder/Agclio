package ai.antigem.ui.drawer

import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.chat.ChatAcpBrand
import ai.antigem.ui.chat.acpBrand
import ai.antigem.ui.components.label
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

internal data class HistoryDrawerAgentFilter(
    val native: AgentKind? = null,
    val acpProviderId: String? = null,
    val label: String,
    val acpBrand: ChatAcpBrand? = null,
) {
    val key: String = acpProviderId ?: requireNotNull(native).name

    fun matches(conversation: Conversation): Boolean =
        !conversation.paseo && if (acpProviderId != null) {
            conversation.acpProvider == acpProviderId
        } else {
            conversation.agent == native && (
                conversation.acpProvider.isNullOrBlank() ||
                    conversation.acpProvider.equals(native?.name, ignoreCase = true)
                )
        }
}

internal fun historyDrawerAgentFilters(
    enabledAgents: Set<AgentKind>,
    conversations: List<Conversation>,
    acpProviders: List<AcpProvider>,
): List<HistoryDrawerAgentFilter?> {
    val nativeAgents = AgentKind.entries.filter { agent ->
        agent in enabledAgents || conversations.any {
            !it.paseo && it.agent == agent && it.acpBrand(acpProviders) == null
        }
    }
    val customAgents = conversations.asSequence()
        .filterNot { it.paseo || it.acpProvider.isNullOrBlank() }
        .distinctBy { it.acpProvider }
        .mapNotNull { conversation ->
            conversation.acpBrand(acpProviders)?.let {
                HistoryDrawerAgentFilter(acpProviderId = conversation.acpProvider, label = it.name, acpBrand = it)
            }
        }
        .sortedWith(compareBy({ it.label.lowercase() }, { it.key }))
        .toList()
    return listOf(null) + nativeAgents.map {
        HistoryDrawerAgentFilter(native = it, label = it.label())
    } + customAgents
}

internal data class HistoryDrawerPage(
    val scopedConversations: List<Conversation>,
    val filtered: List<Conversation>,
    val subagentsByParent: Map<String, List<Conversation>>,
    val topLevelChats: List<Conversation>,
    val pinnedRootChats: List<Conversation>,
    val selectedAncestors: List<String>,
    val grouped: Map<String, List<Conversation>>,
    val groupLabels: Map<String, String>,
    val workspaceEntries: List<Pair<String, List<Conversation>>>,
    val quickChats: List<Conversation>,
)

// Every animated route owns its own projection and ordering.
@Composable
internal fun rememberHistoryDrawerPage(
    visibleConversations: List<Conversation>,
    agentFilter: HistoryDrawerAgentFilter?,
    searchQuery: String,
    pinnedIds: Set<String>,
    groupByWorkspace: Boolean,
    drawerVisible: Boolean,
    showArchived: Boolean,
    teamsOnly: Boolean,
    currentConversationId: String?,
): HistoryDrawerPage {
    val scopedConversations = remember(visibleConversations, agentFilter) {
        val visible = visibleConversations.filterNot { it.hideFromConversationList }
        if (agentFilter == null) visible else visible.filter(agentFilter::matches)
    }
    val filtered = remember(scopedConversations, searchQuery) {
        if (searchQuery.isBlank()) scopedConversations
        else scopedConversations.filter {
            it.title.contains(searchQuery, ignoreCase = true) ||
                (it.subagentRole?.contains(searchQuery, ignoreCase = true) == true)
        }
    }

    val (subagentsByParent, rootChats) = remember(filtered) {
        val ids = filtered.mapTo(HashSet()) { it.id }
        val (children, roots) = filtered.partition { conv ->
            val parentId = conv.parentConversationId
            parentId != null && parentId != conv.id && parentId in ids
        }
        children.groupBy { it.parentConversationId!! } to roots
    }
    val topLevelChats = remember(groupByWorkspace, rootChats, pinnedIds) {
        if (groupByWorkspace) rootChats else rootChats.sortedByDescending { it.isPinnedEffective(pinnedIds) }
    }
    val pinnedRootChats = remember(rootChats, pinnedIds) {
        rootChats.filter { it.isPinnedEffective(pinnedIds) }.sortedByDescending { it.updatedAt }
    }

    val selectedAncestors = remember(filtered, currentConversationId) {
        historyAncestorIds(filtered, currentConversationId)
    }

    // Keep workspaces intact even when a chat inside them is pinned (pinned chats surface in Tier 1 strip).
    val rankedGroups = remember(groupByWorkspace, rootChats) {
        if (groupByWorkspace) historyOrderedGroups(rootChats, emptySet()) else emptyMap()
    }
    var groupOrder by remember(drawerVisible, showArchived, teamsOnly, searchQuery, groupByWorkspace) {
        mutableStateOf(emptyList<String>())
    }
    var chatOrder by remember(drawerVisible, showArchived, teamsOnly, searchQuery, groupByWorkspace) {
        mutableStateOf(emptyMap<String, List<String>>())
    }
    val groupKeys = rankedGroups.keys
    val chatKeys = remember(rankedGroups) {
        rankedGroups.mapValues { (_, chats) -> chats.map { it.id }.toSet() }
    }
    val grouped = remember(rankedGroups, groupOrder, chatOrder) {
        historyStableOrder(groupOrder, groupKeys.toList())
            .associateWith { key ->
                val chats = rankedGroups.getValue(key)
                val previous = chatOrder[key].orEmpty()
                if (previous.isEmpty()) chats else {
                    val byId = chats.associateBy { it.id }
                    historyStableOrder(previous, chats.map { it.id }).mapNotNull(byId::get)
                }
            }
    }
    LaunchedEffect(drawerVisible, groupByWorkspace, showArchived, teamsOnly, searchQuery, groupKeys, chatKeys) {
        if (drawerVisible && groupByWorkspace) {
            groupOrder = grouped.keys.toList()
            chatOrder = grouped.mapValues { (_, chats) -> chats.map { it.id } }
        }
    }
    val groupLabels = remember(grouped) {
        grouped.mapValues { (key, chats) -> historyWorkspaceLabel(key, chats.first()) }
    }
    val workspaceEntries = remember(grouped) {
        grouped.entries
            .filter { (key, _) -> key != NO_WORKSPACE_GROUP && key != PINNED_GROUP }
            .map { it.key to it.value }
    }
    val quickChats = remember(grouped) {
        grouped[NO_WORKSPACE_GROUP].orEmpty()
    }

    return HistoryDrawerPage(
        scopedConversations, filtered, subagentsByParent, topLevelChats, pinnedRootChats,
        selectedAncestors, grouped, groupLabels, workspaceEntries, quickChats,
    )
}
