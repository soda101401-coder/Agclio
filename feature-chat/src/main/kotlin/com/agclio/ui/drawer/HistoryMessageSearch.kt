package com.agclio.ui.drawer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.agclio.data.history.UnifiedConversationStore
import com.agclio.data.session.SessionKey
import com.agclio.data.session.toProviderId
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

internal data class HistoryMessageSearchState(
    val scope: String,
    val total: Int,
    val eligible: Int,
    val rows: List<UnifiedConversationStore.MessageSearchResult> = emptyList(),
    val running: Boolean = false,
    val stopped: Boolean = false,
    val failed: Boolean = false,
    val supported: Boolean = true,
) {
    val hits = rows.mapNotNull { row -> row.hit?.let { row.key to it } }.toMap()
    val incomplete = total - eligible + rows.count { !it.available || it.partial }
    val checked: Int get() = rows.size
    val complete: Boolean get() = supported && checked == total && incomplete == 0
    fun hit(profile: String, conversation: Conversation) =
        hits[SessionKey(profile, conversation.toProviderId(), conversation.id)]
}

internal class HistoryMessageSearchController(
    val state: HistoryMessageSearchState,
    val onStop: () -> Unit,
    val onResume: () -> Unit,
)

internal fun historyMessageCandidates(
    scope: String,
    owner: HistoryDrawerOwner,
    conversations: List<Conversation>,
): List<SessionKey> {
    if (!scope.startsWith("shared-local:")) return emptyList()
    val profile = scope.substringAfterLast(':')
    if (profile.isBlank() || owner.profile.isNotBlank() && owner.profile != profile) return emptyList()
    // These are the already authorized, DOT-isolation-filtered ordinary
    // directory rows supplied by the visible history page, not provider files.
    return conversations.asSequence()
        .filterNot { it.hideFromConversationList || it.isCloud || it.id.isBlank() }
        .map { SessionKey(profile, it.toProviderId(), it.id) }
        // DSH may use an independent remote route while the global app is
        // local. Never search that remote selection through the local store.
        .filter { key -> owner.hostScopes[key.provider]?.let { it == scope } ?: true }
        .distinct().toList()
}

/** A new exact query/scope cancels the previous HTTP call; only bounded result
 * pages are retained. No requests while the search dialog is closed or empty. */
@Composable
internal fun rememberHistoryMessageSearch(
    owner: HistoryDrawerOwner,
    query: String,
    conversations: List<Conversation>,
): HistoryMessageSearchController {
    val scope = UnifiedConversationStore.storageScope()
    val needle = query.trim()
    val candidates = remember(scope, owner, conversations) { historyMessageCandidates(scope, owner, conversations) }
    val supported = scope.startsWith("shared-local:") &&
        (owner.profile.isBlank() || owner.profile == scope.substringAfterLast(':')) &&
        needle.codePointCount(0, needle.length) <= UnifiedConversationStore.MESSAGE_SEARCH_QUERY_MAX
    var state by remember(scope, owner, needle, candidates, conversations.size) {
        mutableStateOf(HistoryMessageSearchState(scope, conversations.size, candidates.size, running = needle.isNotBlank() && supported && candidates.isNotEmpty(), supported = supported))
    }
    var paused by remember(scope, owner, needle, candidates) { mutableStateOf(false) }
    var attempt by remember(scope, owner, needle, candidates) { mutableStateOf(0) }
    // Explicit query, not the compact drawer's normal title filter or startup.
    LaunchedEffect(scope, owner, needle, candidates, paused, attempt) {
        if (needle.isBlank() || !supported || paused || state.checked >= candidates.size) return@LaunchedEffect
        state = state.copy(running = true, stopped = false, failed = false)
        if (state.checked == 0) delay(320)
        while (state.checked < candidates.size) {
            if (paused || scope != UnifiedConversationStore.storageScope()) return@LaunchedEffect
            val page = candidates.subList(state.checked, (state.checked + UnifiedConversationStore.MESSAGE_SEARCH_PAGE).coerceAtMost(candidates.size))
            val result = UnifiedConversationStore.searchMessages(needle, page, scope)
            if (paused || scope != UnifiedConversationStore.storageScope()) return@LaunchedEffect
            val rows = result.getOrNull()
            if (rows == null) {
                state = state.copy(running = false, failed = true)
                return@LaunchedEffect
            }
            state = state.copy(rows = state.rows + rows)
            yield()
        }
        state = state.copy(running = false)
    }
    return HistoryMessageSearchController(
        state = state,
        onStop = {
            paused = true
            state = state.copy(running = false, stopped = true)
        },
        onResume = {
            paused = false
            attempt++
        },
    )
}

/** Legacy directory previews may cut a private wire block in half. Only
 * search/display a summary already suitable as plain metadata. Actual body
 * matching is performed by the Rust public-message projection. */
internal fun historySearchPublicSummary(summary: String?): String? = summary?.takeUnless { text ->
    listOf("<!--", "<thought", "<tool_call", "<error", "<antigem-expansion", "<attached-files",
        "<realtime_delegation", "<transcript_delta", "<execute_command", "<web_search", "<read_url",
        "<ask_choices", "<user_choice", "agclio-memory", "antigem-memory")
        .any { marker -> text.contains(marker, ignoreCase = true) }
}
