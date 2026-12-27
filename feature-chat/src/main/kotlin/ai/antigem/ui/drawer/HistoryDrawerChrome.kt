package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp

@Composable
internal fun BoxScope.HistoryDrawerChrome(
    drawerVisible: Boolean,
    topBarVisible: Boolean,
    topEdgeHeight: Dp,
    bottomEdgeHeight: Dp,
    statusBarTop: Dp,
    bottomControlInsets: Modifier,
    drawerDockCollapseProgress: () -> Float,
    reducedMotion: Boolean,
    canvas: Color,
    card: Color,
    colors: ColorScheme,
    selectedTeamTitle: String?,
    showArchived: Boolean,
    searchFocusRequester: FocusRequester,
    filterAgents: List<HistoryDrawerAgentFilter?>,
    agentFilter: HistoryDrawerAgentFilter?,
    conversationCounts: Map<HistoryDrawerAgentFilter?, Int>,
    workbenchOpenState: MutableState<Boolean>,
    teamsOnlyState: MutableState<Boolean>,
    selectedTeamIdState: MutableState<String?>,
    searchActiveState: MutableState<Boolean>,
    searchQueryState: MutableState<String>,
    searchFocusedState: MutableState<Boolean>,
    advancedQueryState: MutableState<String?>,
    dismissKeyboard: () -> Unit,
    onToggleShowArchived: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onRequestKeyboardShow: () -> Unit,
    selectAgent: (HistoryDrawerAgentFilter?) -> Unit,
    onNewChat: () -> Unit,
) {
    var workbenchOpen by workbenchOpenState
    var teamsOnly by teamsOnlyState
    var selectedTeamId by selectedTeamIdState
    var searchActive by searchActiveState
    var searchQuery by searchQueryState
    var searchFocused by searchFocusedState
    var advancedQuery by advancedQueryState

    val topTitle = when {
        teamsOnly -> selectedTeamTitle ?: stringResource(R.string.chat_history_drawer_team)
        showArchived -> stringResource(R.string.chat_history_drawer_archived_title)
        else -> agentFilter?.label ?: stringResource(R.string.chat_history_drawer_home_title)
    }
    ChatHistoryDrawerChromeOverlays(
        drawerVisible = drawerVisible,
        topBarVisible = topBarVisible,
        topEdgeHeight = topEdgeHeight,
        bottomEdgeHeight = bottomEdgeHeight,
        statusBarTop = statusBarTop,
        bottomControlInsets = bottomControlInsets,
        drawerDockCollapseProgress = drawerDockCollapseProgress,
        reducedMotion = reducedMotion,
        canvas = canvas,
        card = card,
        colors = colors,
        topTitle = topTitle,
        workbenchOpen = workbenchOpen,
        teamsOnly = teamsOnly,
        showArchived = showArchived,
        searchActive = searchActive,
        searchQuery = searchQuery,
        searchFocusRequester = searchFocusRequester,
        filterAgents = filterAgents,
        agentFilter = agentFilter,
        conversationCounts = conversationCounts,
        onLeadingClick = {
            dismissKeyboard()
            when {
                teamsOnly -> if (selectedTeamId != null) selectedTeamId = null else teamsOnly = false
                showArchived -> onToggleShowArchived(false)
                else -> onOpenSettings()
            }
        },
        onToggleWorkbench = {
            dismissKeyboard()
            workbenchOpen = !workbenchOpen
        },
        onSearchQueryChange = {
            searchQuery = it
            onSearchQueryChange(it)
        },
        onSearchFocusChange = { searchFocused = it },
        onSubmitSearch = {
            dismissKeyboard()
            searchActive = false
            if (!teamsOnly) advancedQuery = searchQuery
        },
        onClearSearch = {
            dismissKeyboard()
            searchQuery = ""
            onSearchQueryChange("")
            searchActive = false
        },
        onOpenSearch = {
            if (drawerVisible) {
                workbenchOpen = false
                searchActive = true
            }
        },
        onRequestKeyboardShow = onRequestKeyboardShow,
        onSelectAgent = { agent ->
            teamsOnly = false
            selectAgent(agent)
        },
        onNewChat = { dismissKeyboard(); onNewChat() },
    )
}
