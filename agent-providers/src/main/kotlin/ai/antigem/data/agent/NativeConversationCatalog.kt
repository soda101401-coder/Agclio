package ai.antigem.data.agent

import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.MutableStateFlow

/** Worker-owned native catalog and unacknowledged local rows, shared by native adapters. */
internal class NativeConversationCatalog(
    private val rows: MutableStateFlow<List<Conversation>>,
    private val store: ChatSessionStore,
    private val running: Set<String>,
    private val projectLocalRunning: Boolean,
) {
    val localRows = LinkedHashMap<String, Conversation>()
    var nativeRows: List<Conversation> = emptyList()

    private fun projectRunning(row: Conversation): Conversation {
        val active = row.id in running
        return if (row.isRunning == active) row else row.copy(isRunning = active)
    }

    fun publish(serverList: List<Conversation>? = null) {
        if (serverList != null) nativeRows = serverList
        val local = if (projectLocalRunning) localRows.values.map(::projectRunning) else localRows.values
        rows.value = mergeAgentConversations(local, nativeRows.map(::projectRunning))
    }

    /** A native detail response supersedes the optimistic local row. */
    fun acknowledge(summary: Conversation) {
        localRows.remove(summary.id)
        publish(nativeRows.filterNot { it.id == summary.id } + summary)
    }

    fun update(id: String, updateFocus: Boolean = true, transform: (Conversation) -> Conversation) {
        nativeRows = nativeRows.withUpdatedConversation(id, transform)
        localRows[id]?.let { localRows[id] = transform(it) }
        publish()
        if (updateFocus) store.currentConversation.updateFocusedConversation(id, transform)
    }

    fun archive(id: String, archived: Boolean): Boolean {
        if (nativeRows.none { it.id == id }) return false
        update(id) { it.copy(archived = archived) }
        return true
    }

    fun rename(id: String, title: String) = update(id) { it.copy(title = title) }
}
