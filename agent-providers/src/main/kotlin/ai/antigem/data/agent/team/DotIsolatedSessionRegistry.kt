package ai.antigem.data.agent.team

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent registry of all backend conversation / session IDs created by Dot (Solo, Group,
 * or Voice). Lives in `agent-providers` so [DotGroupRuntime] and team providers can record IDs
 * synchronously at creation time—preventing any Dot session from ever appearing in the main
 * Workspace history drawer, even transiently or after clearing Dot chat history.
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
            var changed = false
            val next = LinkedHashSet<String>(current.size + idsToAdd.size).apply {
                addAll(current)
                for (raw in idsToAdd) {
                    val clean = raw.trim()
                    if (clean.isNotEmpty() && add(clean)) {
                        changed = true
                    }
                }
            }
            if (!changed) return
            _ids.value = next
            prefs.edit().putStringSet(KEY_IDS, next).apply()
        }
    }

    fun contains(id: String?): Boolean {
        val clean = id?.trim().orEmpty()
        return clean.isNotEmpty() && clean in _ids.value
    }

    companion object {
        private const val PREFS_NAME = "dot_isolated_sessions"
        private const val KEY_IDS = "session_ids"

        @Volatile
        private var instance: DotIsolatedSessionRegistry? = null

        fun get(context: Context): DotIsolatedSessionRegistry =
            instance ?: synchronized(this) {
                instance ?: DotIsolatedSessionRegistry(context.applicationContext).also { instance = it }
            }
    }
}
