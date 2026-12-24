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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class HistoryDrawerAgentFilter(
    val native: AgentKind? = null,
    val acpProviderId: String? = null,
    val isPaseo: Boolean = false,
    val label: String,
    val acpBrand: ChatAcpBrand? = null,
) {
    val key: String = when {
        isPaseo -> "PASEO"
        acpProviderId != null -> acpProviderId
        else -> requireNotNull(native).name
    }

    fun matches(conversation: Conversation): Boolean = when {
        isPaseo -> conversation.paseo
        conversation.paseo -> false
        acpProviderId != null -> conversation.acpProvider == acpProviderId
        else -> conversation.agent == native && (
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
    val paseoFilters = if (conversations.any { it.paseo }) {
        listOf(HistoryDrawerAgentFilter(isPaseo = true, label = "Paseo"))
    } else emptyList()
    return listOf(null) + nativeAgents.map {
        HistoryDrawerAgentFilter(native = it, label = it.label())
    } + customAgents + paseoFilters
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
    val formalWorkspaces: List<Pair<String, List<Conversation>>> = emptyList(),
    val systemWorkspaces: List<Pair<String, List<Conversation>>> = emptyList(),
    val flatVisibleTree: List<VisibleChatTreeItem> = emptyList(),
    val quickVisibleTree: List<VisibleChatTreeItem> = emptyList(),
)

private fun buildHistoryDrawerPage(
    visibleConversations: List<Conversation>,
    agentFilter: HistoryDrawerAgentFilter?,
    searchQuery: String,
    pinnedIds: Set<String>,
    groupByWorkspace: Boolean,
    currentConversationId: String?,
    groupOrder: List<String>,
    chatOrder: Map<String, List<String>>,
): HistoryDrawerPage {
    val visible = visibleConversations.filterNot { it.hideFromConversationList }
    val scopedConversations = if (agentFilter == null) visible else visible.filter(agentFilter::matches)
    val filtered = if (searchQuery.isBlank()) scopedConversations else {
        scopedConversations.filter {
            it.title.contains(searchQuery, ignoreCase = true) ||
                (it.subagentRole?.contains(searchQuery, ignoreCase = true) == true)
        }
    }

    val ids = filtered.mapTo(HashSet()) { it.id }
    val (children, rootChats) = filtered.partition { conv ->
        val parentId = conv.parentConversationId
        parentId != null && parentId != conv.id && parentId in ids
    }
    val subagentsByParent = children.groupBy { it.parentConversationId!! }
    val topLevelChats = if (groupByWorkspace) rootChats else rootChats.sortedByDescending { it.isPinnedEffective(pinnedIds) }
    val pinnedRootChats = rootChats.filter { it.isPinnedEffective(pinnedIds) }.sortedByDescending { it.updatedAt }
    val selectedAncestors = historyAncestorIds(filtered, currentConversationId)

    // Keep workspaces intact even when a chat inside them is pinned (pinned chats surface in Tier 1 strip).
    val rankedGroups = if (groupByWorkspace) historyOrderedGroups(rootChats, emptySet()) else emptyMap()
    val groupKeys = rankedGroups.keys.toList()
    val grouped = historyStableOrder(groupOrder, groupKeys).associateWith { key ->
        val chats = rankedGroups.getValue(key)
        val previous = chatOrder[key].orEmpty()
        if (previous.isEmpty()) chats else {
            val byId = chats.associateBy { it.id }
            historyStableOrder(previous, chats.map { it.id }).mapNotNull(byId::get)
        }
    }
    val groupLabels = grouped.mapValues { (key, chats) -> historyWorkspaceLabel(key, chats.first()) }
    val workspaceEntries = grouped.entries
        .filter { (key, _) -> key != NO_WORKSPACE_GROUP && key != PINNED_GROUP }
        .map { it.key to it.value }
    val (systemWorkspaces, formalWorkspaces) = workspaceEntries.partition { (key, _) ->
        isSystemOrTempWorkspaceKey(key)
    }
    val quickChats = grouped[NO_WORKSPACE_GROUP].orEmpty()
    val flatVisibleTree = buildVisibleChatTree(topLevelChats, subagentsByParent, emptySet())
    val quickVisibleTree = if (quickChats.isNotEmpty()) {
        buildVisibleChatTree(quickChats, subagentsByParent, emptySet())
    } else {
        emptyList()
    }

    return HistoryDrawerPage(
        scopedConversations = scopedConversations,
        filtered = filtered,
        subagentsByParent = subagentsByParent,
        topLevelChats = topLevelChats,
        pinnedRootChats = pinnedRootChats,
        selectedAncestors = selectedAncestors,
        grouped = grouped,
        groupLabels = groupLabels,
        workspaceEntries = workspaceEntries,
        quickChats = quickChats,
        formalWorkspaces = formalWorkspaces,
        systemWorkspaces = systemWorkspaces,
        flatVisibleTree = flatVisibleTree,
        quickVisibleTree = quickVisibleTree,
    )
}

// Every animated route owns its own projection and ordering, computed off the main thread.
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
    var groupOrder by remember(drawerVisible, showArchived, teamsOnly, searchQuery, groupByWorkspace) {
        mutableStateOf(emptyList<String>())
    }
    var chatOrder by remember(drawerVisible, showArchived, teamsOnly, searchQuery, groupByWorkspace) {
        mutableStateOf(emptyMap<String, List<String>>())
    }
    val initialPage = remember {
        buildHistoryDrawerPage(
            visibleConversations = visibleConversations,
            agentFilter = agentFilter,
            searchQuery = searchQuery,
            pinnedIds = pinnedIds,
            groupByWorkspace = groupByWorkspace,
            currentConversationId = currentConversationId,
            groupOrder = groupOrder,
            chatOrder = chatOrder,
        )
    }
    val page by produceState(
        initialValue = initialPage,
        visibleConversations,
        agentFilter,
        searchQuery,
        pinnedIds,
        groupByWorkspace,
        currentConversationId,
        groupOrder,
        chatOrder,
    ) {
        value = withContext(Dispatchers.Default) {
            buildHistoryDrawerPage(
                visibleConversations = visibleConversations,
                agentFilter = agentFilter,
                searchQuery = searchQuery,
                pinnedIds = pinnedIds,
                groupByWorkspace = groupByWorkspace,
                currentConversationId = currentConversationId,
                groupOrder = groupOrder,
                chatOrder = chatOrder,
            )
        }
    }
    LaunchedEffect(drawerVisible, groupByWorkspace, showArchived, teamsOnly, searchQuery, page.grouped) {
        if (drawerVisible && groupByWorkspace) {
            val nextGroupOrder = page.grouped.keys.toList()
            val nextChatOrder = page.grouped.mapValues { (_, chats) -> chats.map { it.id } }
            if (nextGroupOrder != groupOrder) groupOrder = nextGroupOrder
            if (nextChatOrder != chatOrder) chatOrder = nextChatOrder
        }
    }
    return page
}
