package ai.antigem.data.agent.team

import ai.antigem.domain.model.Conversation
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent registry and branch-isolation guard for all backend conversation / session IDs
 * created by Dot (Solo, Group, or Voice).
 *
 * Lives in `agent-providers` so every native team provider and backend catalog can enforce a hard
 * two-branch boundary between Dot chats and the main Workspace chat list—preventing Dot sessions
 * from ever surfacing in main history drawers, boot caches, notifications, or MCP bridges, and
 * retroactively catching legacy leaked Dot sessions whose IDs were not yet recorded locally.
 */
class DotIsolatedSessionRegistry private constructor(appContext: Context) {

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val _ids = MutableStateFlow(loadInitial())
    val ids: StateFlow<Set<String>> = _ids.asStateFlow()

    private fun loadInitial(): Set<String> =
        prefs.getStringSet(KEY_IDS, emptySet())
            ?.filterTo(LinkedHashSet()) { it.isNotBlank() }
            ?: emptySet()

    fun register(id: String?) {
        val clean = id?.trim().orEmpty()
        if (clean.isEmpty()) return
        synchronized(lock) {
            val current = _ids.value
            if (clean in current) return
            val next = LinkedHashSet<String>(current.size + 1).apply {
                addAll(current)
                add(clean)
            }
            _ids.value = next
            prefs.edit().putStringSet(KEY_IDS, next).apply()
        }
    }

    fun registerAll(idsToAdd: Collection<String>) {
        if (idsToAdd.isEmpty()) return
        synchronized(lock) {
            val current = _ids.value
            var next: LinkedHashSet<String>? = null
            for (raw in idsToAdd) {
                val clean = raw.trim()
                if (clean.isEmpty()) continue
                if (next != null) {
                    next.add(clean)
                } else if (clean !in current) {
                    next = LinkedHashSet<String>(current.size + idsToAdd.size).apply {
                        addAll(current)
                        add(clean)
                    }
                }
            }
            val updated = next ?: return
            _ids.value = updated
            prefs.edit().putStringSet(KEY_IDS, updated).apply()
        }
    }

    fun contains(id: String?): Boolean {
        val clean = id?.trim().orEmpty()
        return clean.isNotEmpty() && clean in _ids.value
    }

    /**
     * Returns true if [conversation] belongs to the isolated Dot branch—either by recorded session
     * ID or by deterministic Dot metadata (Dot sandbox workspace path or legacy leaked Dot prompt
     * markers). When matched by metadata, its IDs are persisted so future checks stay O(1) even if
     * the backend later auto-renames the session title.
     */
    fun isIsolated(conversation: Conversation): Boolean {
        if (contains(conversation.id) || contains(conversation.sessionId)) return true
        if (!isDotIsolatedMetadata(
                workspaceUri = conversation.workspaceUri,
                title = conversation.title,
                summary = conversation.summary,
            )
        ) {
            return false
        }
        val toRecord = buildList(2) {
            if (conversation.id.isNotBlank()) add(conversation.id)
            if (conversation.sessionId.isNotBlank() && conversation.sessionId != conversation.id) {
                add(conversation.sessionId)
            }
        }
        if (toRecord.isNotEmpty()) registerAll(toRecord)
        return true
    }

    /** Filters out all Dot-isolated conversations before publishing to the main Workspace branch. */
    fun filterMainBranch(conversations: List<Conversation>): List<Conversation> {
        if (conversations.isEmpty()) return conversations
        var anyFiltered = false
        val kept = ArrayList<Conversation>(conversations.size)
        for (conv in conversations) {
            if (isIsolated(conv)) {
                anyFiltered = true
            } else {
                kept.add(conv)
            }
        }
        return if (anyFiltered) kept else conversations
    }

    companion object {
        private const val PREFS_NAME = "dot_isolated_sessions"
        private const val KEY_IDS = "session_ids"

        private val LEGACY_DOT_PROMPT_MARKERS = listOf(
            "you are dot, a personal im companion",
            "(isolated from workspace and coding sessions)",
        )

        /**
         * Pure metadata predicate for Dot branch isolation, usable in unit tests without Android
         * [Context]. Matches:
         * 1. Sessions bound to Dot's private sandbox directory (`.../team-dot/workspace` or `.../team-dot`).
         * 2. Legacy leaked Dot sessions whose title or summary still carries Dot's built-in IM prompt header.
         */
        fun isDotIsolatedMetadata(
            workspaceUri: String?,
            title: String?,
            summary: String? = null,
        ): Boolean {
            if (isDotSandboxPath(workspaceUri)) return true
            if (containsLegacyDotPromptMarker(title)) return true
            if (containsLegacyDotPromptMarker(summary)) return true
            return false
        }

        internal fun isDotSandboxPath(rawPath: String?): Boolean {
            val normalized = rawPath?.trim()
                ?.removePrefix("file://")
                ?.replace('\\', '/')
                ?.trimEnd('/')
                ?.lowercase()
                .orEmpty()
            if (normalized.isEmpty()) return false
            return normalized.endsWith("/team-dot/workspace") ||
                normalized.contains("/team-dot/workspace/") ||
                normalized.endsWith("/team-dot")
        }

        internal fun containsLegacyDotPromptMarker(text: String?): Boolean {
            val lower = text?.trim()?.lowercase().orEmpty()
            if (lower.isEmpty()) return false
            return LEGACY_DOT_PROMPT_MARKERS.any { marker -> lower.contains(marker) }
        }

        @Volatile
        private var instance: DotIsolatedSessionRegistry? = null

        fun get(context: Context): DotIsolatedSessionRegistry =
            instance ?: synchronized(this) {
                instance ?: DotIsolatedSessionRegistry(context.applicationContext).also { instance = it }
            }
    }
}
