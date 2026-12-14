package ai.antigem.data.remote

import java.util.UUID

/** An extra restriction on the built-in MCP's ordinary device authentication, not a new credential. */
object AndroidPhoneReadScope {
    const val SERVER = "android_automation_mcp"
    const val HEADER = "X-Agclio-Phone-Read-Scope"
    const val TOOL = "android_get_ui_tree"

    class Scope internal constructor(
        val token: String,
        private val generation: Long,
        private val authorizationGeneration: () -> Long?,
        private val currentThread: (String) -> Boolean,
    ) {
        @Volatile internal var threadId: String? = null
            private set

        fun bind(id: String) {
            check(id.isNotBlank() && threadId == null)
            threadId = id
        }

        fun discard() = synchronized(scopes) { scopes.remove(token); Unit }

        internal fun isCurrent(id: String): Boolean =
            threadId == id && currentThread(id) && authorizationGeneration() == generation
    }

    private val scopes = linkedMapOf<String, Scope>()

    fun reserve(generation: Long, authorizationGeneration: () -> Long?, currentThread: (String) -> Boolean): Scope = synchronized(scopes) {
        if (scopes.size >= 64) scopes.remove(scopes.keys.first())
        Scope(UUID.randomUUID().toString(), generation, authorizationGeneration, currentThread).also { scopes[it.token] = it }
    }

    fun hasActiveScope(threadId: String): Boolean {
        val matching = synchronized(scopes) { scopes.values.filter { it.threadId == threadId } }
        return matching.any { it.isCurrent(threadId) }
    }

    internal fun allows(token: String, threadId: String?): Boolean {
        val scope = synchronized(scopes) { scopes[token] } ?: return false
        return !threadId.isNullOrBlank() && scope.isCurrent(threadId)
    }
}
