package ai.antigem.data.agent

import ai.antigem.data.remote.ConversationCatalogBridgeClient
import ai.antigem.data.remote.ConversationCatalogRowDto
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Worker-owned native catalog and unacknowledged local rows, shared by native adapters. */
internal class NativeConversationCatalog(
    private val rows: MutableStateFlow<List<Conversation>>,
    private val store: ChatSessionStore,
    private val running: Set<String>,
    private val projectLocalRunning: Boolean,
    private val exclude: ((Conversation) -> Boolean)? = null,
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
        val merged = mergeAgentConversations(local, nativeRows.map(::projectRunning))
        val predicate = exclude
        rows.value = if (predicate == null) merged else merged.filterNot(predicate)
        val scope = ConversationCatalogBridgeClient.localStorageScope()
        if ((serverList != null || localRows.isNotEmpty()) && scope != null) {
            val nativeDtos = (serverList ?: nativeRows).map {
                ConversationCatalogRowDto.fromConversation(projectRunning(it), localOptimistic = false)
            }
            val localDtos = local.map {
                ConversationCatalogRowDto.fromConversation(it, localOptimistic = true)
            }
            syncScope.launch {
                if (localDtos.isNotEmpty()) {
                    runCatching { ConversationCatalogBridgeClient.upsert(rows = localDtos, source = "local", scope = scope) }
                }
                if (nativeDtos.isNotEmpty()) {
                    runCatching { ConversationCatalogBridgeClient.upsert(rows = nativeDtos, source = "native", scope = scope) }
                }
            }
        }
    }

    /** A native detail response supersedes the optimistic local row. */
    fun acknowledge(summary: Conversation) {
        localRows.remove(summary.id)
        publish(nativeRows.filterNot { it.id == summary.id } + summary)
        ConversationCatalogBridgeClient.localStorageScope()?.let { scope ->
            val dto = ConversationCatalogRowDto.fromConversation(projectRunning(summary), localOptimistic = false)
            syncScope.launch {
                runCatching {
                    ConversationCatalogBridgeClient.upsert(
                        rows = listOf(dto),
                        source = "native",
                        acknowledgeIds = listOf(summary.id),
                        scope = scope,
                    )
                }
            }
        }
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
        ConversationCatalogBridgeClient.localStorageScope()?.let { scope ->
            syncScope.launch {
                runCatching { ConversationCatalogBridgeClient.mutateArchive(id = id, archived = archived, scope = scope) }
            }
        }
        return true
    }

    fun rename(id: String, title: String) {
        update(id) { it.copy(title = title) }
        val clean = title.trim()
        val scope = ConversationCatalogBridgeClient.localStorageScope()
        if (clean.isNotEmpty() && scope != null) {
            syncScope.launch {
                runCatching { ConversationCatalogBridgeClient.mutateRename(id = id, title = clean, scope = scope) }
            }
        }
    }

    companion object {
        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    }
}
