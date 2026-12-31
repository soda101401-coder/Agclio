package com.agclio.ui.drawer

import com.agclio.data.session.displayConversationTitle
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

import com.agclio.data.agent.acp.AcpProvider
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionRunDirectory
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.ui.chat.ChatAcpBrand
import com.agclio.ui.chat.acpBrand
import com.agclio.ui.components.label
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class HistoryDrawerAgentFilter(
    val native: AgentKind? = null,
    val acpProviderId: String? = null,
    val label: String,
    val acpBrand: ChatAcpBrand? = null,
) {
    val key: String = when {
        acpProviderId != null -> acpProviderId
        else -> requireNotNull(native).name
    }

    fun matches(conversation: Conversation): Boolean = when {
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
            it.agent == agent && it.acpBrand(acpProviders) == null
        }
    }
    val customAgents = conversations.asSequence()
        .filterNot { it.acpProvider.isNullOrBlank() }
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
    val formalWorkspaces: List<Pair<String, List<Conversation>>> = emptyList(),
    val systemWorkspaces: List<Pair<String, List<Conversation>>> = emptyList(),
    val flatVisibleTree: List<VisibleChatTreeItem> = emptyList(),
    val quickVisibleTree: List<VisibleChatTreeItem> = emptyList(),
)

internal fun buildHistoryDrawerPage(
    visibleConversations: List<Conversation>,
    agentFilter: HistoryDrawerAgentFilter?,
    searchQuery: String,
    pinnedIds: Set<String>,
    groupByWorkspace: Boolean,
    currentConversationId: String?,
    groupOrder: List<String>,
    chatOrder: Map<String, List<String>>,
    newChatTitle: String = "New Chat",
    unknownTitle: String = "Conversation",
): HistoryDrawerPage {
    val visible = visibleConversations.filterNot { it.hideFromConversationList }
    val scopedConversations = if (agentFilter == null) visible else visible.filter(agentFilter::matches)
    val filtered = if (searchQuery.isBlank()) scopedConversations else {
        scopedConversations.filter {
            it.displayConversationTitle(newChatTitle, unknownTitle).contains(searchQuery, ignoreCase = true) ||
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

/** Derived display data only; the existing conversation directory remains the owner. */
internal data class HistoryDrawerOwner(
    val profile: String,
    val hostScopes: Map<ProviderId, String>,
)

internal fun SessionRunDirectory.historyDrawerOwner() =
    HistoryDrawerOwner(profile, hosts.mapValues { (_, host) -> host.scope })

internal data class HistoryDrawerRoute(
    val owner: HistoryDrawerOwner,
    val agentKey: String?,
    val query: String,
    val projects: Boolean,
    val archived: Boolean,
)

internal class HistoryDrawerCatalog(
    val visible: List<Conversation>,
    val pinnedIds: Set<String>,
    val filters: List<HistoryDrawerAgentFilter?>,
    val counts: Map<HistoryDrawerAgentFilter?, Int>,
    val allConversations: List<Conversation>,
)

internal fun buildHistoryDrawerCatalog(
    conversations: List<Conversation>,
    enabledAgents: Set<AgentKind>,
    acpProviders: List<AcpProvider>,
    showArchived: Boolean,
): HistoryDrawerCatalog {
    val archivedIds = archivedConversationIds(conversations)
    val visible = conversations.filter { !it.hideFromConversationList && (it.id in archivedIds) == showArchived }
    val filters = historyDrawerAgentFilters(enabledAgents, conversations, acpProviders)
    val counts = filters.associateWith { filter ->
        if (filter == null) visible.size else visible.count(filter::matches)
    }
    val pinnedIds = conversations.filter { it.pinned }.mapTo(LinkedHashSet()) { it.id }
    return HistoryDrawerCatalog(visible, pinnedIds, filters, counts, conversations)
}

/** A first real directory can fill the empty shell during opening, then holds until motion settles. */
@Composable
internal fun <T : Any> rememberHistoryFirstProjection(value: T?, hasRows: (T) -> Boolean): T? {
    val active = com.agclio.ui.designsystem.LocalRouteMotionActive.current
    val reduced = com.agclio.theme.LocalReducedMotion.current
    var committed by remember { mutableStateOf(value) }
    if (reduced || !active || (value != null && hasRows(value) && committed?.let(hasRows) != true)) {
        committed = value
    }
    return committed
}

/** One dispatcher boundary for loaded-summary preparation; no I/O, retries or background service. */
internal suspend fun <T> prepareHistoryDrawerProjection(build: () -> T): T =
    withContext(Dispatchers.Default) { build() }

@Composable
internal fun rememberHistoryDrawerCatalog(
    owner: HistoryDrawerOwner,
    conversations: List<Conversation>,
    enabledAgents: Set<AgentKind>,
    acpProviders: List<AcpProvider>,
    showArchived: Boolean,
): HistoryDrawerCatalog? {
    var catalog by remember(owner, showArchived) { mutableStateOf<HistoryDrawerCatalog?>(null) }
    LaunchedEffect(owner, showArchived, conversations, enabledAgents, acpProviders) {
        catalog = prepareHistoryDrawerProjection {
            buildHistoryDrawerCatalog(conversations, enabledAgents, acpProviders, showArchived)
        }
    }
    return catalog
}

internal val EmptyHistoryDrawerPage = HistoryDrawerPage(
    scopedConversations = emptyList(), filtered = emptyList(), subagentsByParent = emptyMap(),
    topLevelChats = emptyList(), pinnedRootChats = emptyList(), selectedAncestors = emptyList(),
    grouped = emptyMap(), groupLabels = emptyMap(), workspaceEntries = emptyList(), quickChats = emptyList(),
)

internal class HistoryDrawerRenderPage(
    val route: HistoryDrawerRoute,
    val page: HistoryDrawerPage,
    val agentSections: List<AgentViewRenderSection>,
    val runTargets: List<DrawerRunTarget>,
    val globalRunTargets: List<DrawerRunTarget>,
    val runningIds: Set<String>,
)

/** Only a confirmed snapshot for this exact presentation can serve as its visible content. */
internal fun matchingHistoryDrawerPage(
    route: HistoryDrawerRoute,
    current: HistoryDrawerRenderPage?,
    last: HistoryDrawerRenderPage?,
    previous: HistoryDrawerRenderPage?,
): HistoryDrawerRenderPage? = current?.takeIf { it.route == route }
    ?: last?.takeIf { it.route == route }
    ?: previous?.takeIf { it.route == route }

internal fun buildHistoryDrawerRenderPage(
    route: HistoryDrawerRoute,
    catalog: HistoryDrawerCatalog,
    agentFilter: HistoryDrawerAgentFilter?,
    currentConversationId: String?,
    currentRunConversation: Conversation?,
    runStates: SessionRunDirectory,
    connectedAcpIds: Set<String>,
    unavailableNativeAgents: Set<AgentKind>,
    isHubOnline: Boolean,
    openCodeChildWaits: Map<String, AgentRunPhase>,
    groupOrder: List<String>,
    chatOrder: Map<String, List<String>>,
    newChatTitle: String = "New Chat",
    unknownTitle: String = "Conversation",
): HistoryDrawerRenderPage {
    val page = buildHistoryDrawerPage(
        catalog.visible, agentFilter, route.query, catalog.pinnedIds, route.projects,
        currentConversationId, groupOrder, chatOrder, newChatTitle, unknownTitle,
    )
    val sections = if (!route.projects && !route.archived && route.query.isBlank()) {
        val raw = buildAgentViewSections(
            page.topLevelChats, catalog.pinnedIds, runStates, currentConversationId,
            isHubOnline, openCodeChildWaits,
        )
        buildAgentViewRenderSections(raw, page.subagentsByParent)
    } else emptyList()
    val unavailable = if (isHubOnline) unavailableNativeAgents else unavailableNativeAgents + AgentKind.AGY
    val runTargets = historyDrawerRunTargets(
        page.scopedConversations, currentConversationId, runStates,
        connectedAcpIds, unavailable, openCodeChildWaits,
    )
    val global = historyDrawerRunTargets(
        listOfNotNull(currentRunConversation) + catalog.allConversations, null, runStates,
        connectedAcpIds, unavailable, openCodeChildWaits,
    )
    return HistoryDrawerRenderPage(route, page, sections, runTargets, global, runTargets.map { it.conversation.id }.toSet())
}

/**
 * The drawer is composed before opening. Project only loaded conversation summaries here,
 * before the animated list is composed. A new route never inherits a different route's data.
 */
@Composable
internal fun rememberHistoryDrawerPage(
    route: HistoryDrawerRoute,
    catalog: HistoryDrawerCatalog?,
    agentFilter: HistoryDrawerAgentFilter?,
    drawerVisible: Boolean,
    currentConversationId: String?,
    currentRunConversation: Conversation?,
    runStates: SessionRunDirectory,
    connectedAcpIds: Set<String>,
    unavailableNativeAgents: Set<AgentKind>,
    isHubOnline: Boolean,
    openCodeChildWaits: Map<String, AgentRunPhase>,
): HistoryDrawerRenderPage? {
    val newChatTitle = stringResource(R.string.main_ui_new_chat_title)
    val unknownTitle = stringResource(R.string.main_ui_conversation_title)
    var page by remember(route) { mutableStateOf<HistoryDrawerRenderPage?>(null) }
    // Ordering is scoped to a presentation and resets at actual closure/search or route changes.
    val order = remember(route, drawerVisible) { arrayOf<HistoryDrawerPage?>(page?.page.takeIf { drawerVisible }) }
    LaunchedEffect(
        route, catalog, agentFilter, currentConversationId, currentRunConversation,
        runStates, connectedAcpIds, unavailableNativeAgents, isHubOnline, openCodeChildWaits, newChatTitle, unknownTitle,
    ) {
        if (catalog == null) return@LaunchedEffect
        val previous = order[0]
        val next = prepareHistoryDrawerProjection {
            buildHistoryDrawerRenderPage(
                route, catalog, agentFilter, currentConversationId, currentRunConversation,
                runStates, connectedAcpIds, unavailableNativeAgents, isHubOnline, openCodeChildWaits,
                previous?.grouped?.keys?.toList().orEmpty(),
                previous?.grouped?.mapValues { (_, chats) -> chats.map { it.id } }.orEmpty(),
                newChatTitle, unknownTitle,
            )
        }
        // Effect cancellation discards a late result from the former route/input.
        if (drawerVisible && route.projects) order[0] = next.page
        page = next
    }
    return page
}
