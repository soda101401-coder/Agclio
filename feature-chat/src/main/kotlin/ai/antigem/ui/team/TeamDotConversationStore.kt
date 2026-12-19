package ai.antigem.ui.team

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Metadata for an isolated Team Dot conversation thread.
 * Completely independent from the left-side single-agent developer history drawer
 * and cleanly namespaced away from group-chat modules.
 */
internal data class TeamDotThreadMeta(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastPreview: String = "",
    val mode: TeamDotMode = TeamDotMode.COORDINATOR,
    val boundBackendConversationIds: Set<String> = emptySet(),
)

/**
 * Dedicated local conversation & message manager for Team Dot.
 * - Stores Dot threads under `filesDir/team_dot/threads/`.
 * - Exposes [hiddenBackendConversationIds] so [ai.antigem.ui.chat.ChatViewModel.conversations]
 *   automatically filters out Dot/Voice backend sessions from the left-side dev history drawer.
 * - Migrates legacy `team_dot_history.json` into the default thread on first load.
 */
internal class TeamDotConversationStore private constructor(appContext: Context) {
    private val baseDir = File(appContext.filesDir, "team_dot")
    private val threadsDir = File(baseDir, "threads")
    private val indexFile = File(baseDir, "threads_index.json")
    private val legacyHistoryFile = File(appContext.filesDir, "team_dot_history.json")
    private val lock = Any()
    private val retiredHiddenIds = LinkedHashSet<String>()

    private val _threads = MutableStateFlow<List<TeamDotThreadMeta>>(emptyList())
    val threads: StateFlow<List<TeamDotThreadMeta>> = _threads.asStateFlow()

    private val _activeThreadId = MutableStateFlow("")
    val activeThreadId: StateFlow<String> = _activeThreadId.asStateFlow()

    private val _activeMessages = MutableStateFlow<List<TeamDotThreadItem>>(emptyList())
    val activeMessages: StateFlow<List<TeamDotThreadItem>> = _activeMessages.asStateFlow()

    private val _hiddenBackendConversationIds = MutableStateFlow<Set<String>>(emptySet())
    val hiddenBackendConversationIds: StateFlow<Set<String>> = _hiddenBackendConversationIds.asStateFlow()

    init {
        loadIndexAndActiveLocked()
    }

    fun createThread(mode: TeamDotMode = TeamDotMode.COORDINATOR): TeamDotThreadMeta = synchronized(lock) {
        val now = System.currentTimeMillis()
        val meta = TeamDotThreadMeta(
            id = "dot-thread-${UUID.randomUUID()}",
            title = DEFAULT_THREAD_TITLE,
            mode = mode,
            createdAtMs = now,
            updatedAtMs = now,
        )
        _threads.update { listOf(meta) + it }
        _activeThreadId.value = meta.id
        _activeMessages.value = emptyList()
        saveIndexLocked()
        saveMessagesLocked(meta.id, emptyList())
        meta
    }

    fun switchThread(threadId: String): Boolean = synchronized(lock) {
        if (_threads.value.none { it.id == threadId }) return false
        if (_activeThreadId.value == threadId) return true
        _activeThreadId.value = threadId
        _activeMessages.value = loadMessagesLocked(threadId)
        saveIndexLocked()
        true
    }

    fun deleteThread(threadId: String) = synchronized(lock) {
        _threads.value.firstOrNull { it.id == threadId }?.let { removed ->
            retiredHiddenIds.addAll(removed.boundBackendConversationIds)
        }
        val remaining = _threads.value.filterNot { it.id == threadId }
        threadFile(threadId).delete()
        if (remaining.isEmpty()) {
            _threads.value = emptyList()
            createThread()
            recomputeHiddenIdsLocked()
            saveIndexLocked()
        } else {
            _threads.value = remaining
            if (_activeThreadId.value == threadId) {
                val next = remaining.first()
                _activeThreadId.value = next.id
                _activeMessages.value = loadMessagesLocked(next.id)
            }
            recomputeHiddenIdsLocked()
            saveIndexLocked()
        }
    }

    /** Inserts a topic divider while keeping the earlier conversation visible. */
    fun startNewTopic(threadId: String) = synchronized(lock) {
        if (_threads.value.none { it.id == threadId }) return@synchronized
        val divider = TeamDotThreadItem.TopicDivider(
            id = "topic-${UUID.randomUUID()}",
            timestampMs = System.currentTimeMillis(),
        )
        appendMessageToThreadLocked(threadId, divider)
    }

    fun clearThreadMessages(id: String) = synchronized(lock) {
        if (_threads.value.none { it.id == id }) return@synchronized
        if (_activeThreadId.value == id) _activeMessages.value = emptyList()
        _threads.update { list ->
            list.map {
                if (it.id == id) {
                    it.copy(
                        lastPreview = "",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                } else it
            }
        }
        saveMessagesLocked(id, emptyList())
        saveIndexLocked()
    }

    fun appendMessage(item: TeamDotThreadItem) = synchronized(lock) {
        appendMessageToThreadLocked(ensureActiveThreadIdLocked(), item)
    }

    fun appendMessage(threadId: String, item: TeamDotThreadItem) = synchronized(lock) {
        val id = threadId.takeIf { tid -> _threads.value.any { it.id == tid } } ?: return@synchronized
        appendMessageToThreadLocked(id, item)
    }

    fun updateGroupReply(threadId: String, item: TeamDotThreadItem.DotBubble, persist: Boolean) = synchronized(lock) {
        val current = messagesOfThread(threadId).firstOrNull { it.id == item.id } as? TeamDotThreadItem.DotBubble
            ?: return@synchronized
        val inactiveReply = current.groupStatus == GroupBubbleStatus.ABORTED && item.groupStatus == GroupBubbleStatus.ABORTED
        if (current.groupStatus == GroupBubbleStatus.STREAMING || inactiveReply) {
            upsertMessageInThreadLocked(threadId, item, persist)
        }
    }

    private fun appendMessageToThreadLocked(threadId: String, item: TeamDotThreadItem) {
        val isActive = threadId == _activeThreadId.value
        val updated = if (isActive) {
            (_activeMessages.value + item).takeLast(MAX_PERSISTED_MESSAGES)
        } else {
            (loadMessagesLocked(threadId) + item).takeLast(MAX_PERSISTED_MESSAGES)
        }
        if (isActive) _activeMessages.value = updated
        updateThreadSummaryLocked(threadId, item)
        saveMessagesLocked(threadId, updated)
        saveIndexLocked()
    }

    fun upsertMessage(item: TeamDotThreadItem, persist: Boolean = true) = synchronized(lock) {
        upsertMessageInThreadLocked(ensureActiveThreadIdLocked(), item, persist)
    }

    fun upsertMessage(threadId: String, item: TeamDotThreadItem, persist: Boolean = true) = synchronized(lock) {
        val id = threadId.takeIf { tid -> _threads.value.any { it.id == tid } } ?: return@synchronized
        upsertMessageInThreadLocked(id, item, persist)
    }

    private fun upsertMessageInThreadLocked(threadId: String, item: TeamDotThreadItem, persist: Boolean) {
        val isActive = threadId == _activeThreadId.value
        val current = if (isActive) _activeMessages.value else loadMessagesLocked(threadId)
        val idx = current.indexOfFirst { it.id == item.id }
        val updated = if (idx >= 0) {
            current.toMutableList().also { it[idx] = item }
        } else {
            (current + item).takeLast(MAX_PERSISTED_MESSAGES)
        }
        if (isActive) _activeMessages.value = updated
        if (persist) {
            updateThreadSummaryLocked(threadId, item)
            saveMessagesLocked(threadId, updated)
            saveIndexLocked()
        }
    }

    /**
     * Promotes an ephemeral waiting/typing bubble ([fromId]) in-place into [item] so the UI
     * can morph the exact same bubble container without a pop-out / pop-in flicker.
     */
    fun promoteMessage(threadId: String, fromId: String, item: TeamDotThreadItem, persist: Boolean = true) = synchronized(lock) {
        val id = threadId.takeIf { tid -> _threads.value.any { it.id == tid } } ?: return@synchronized
        val isActive = id == _activeThreadId.value
        val current = if (isActive) _activeMessages.value else loadMessagesLocked(id)
        val existingIdx = current.indexOfFirst { it.id == item.id }
        val fromIdx = current.indexOfFirst { it.id == fromId }
        val updated = when {
            existingIdx >= 0 -> current.toMutableList().also { list ->
                list[existingIdx] = item
                if (fromIdx >= 0 && fromIdx != existingIdx) list.removeAt(fromIdx)
            }
            fromIdx >= 0 -> current.toMutableList().also { it[fromIdx] = item }
            else -> (current + item).takeLast(MAX_PERSISTED_MESSAGES)
        }
        if (isActive) _activeMessages.value = updated
        if (persist) {
            updateThreadSummaryLocked(id, item)
            saveMessagesLocked(id, updated)
            saveIndexLocked()
        }
    }

    fun removeMessage(threadId: String, itemId: String, persist: Boolean = false) = synchronized(lock) {
        val id = threadId.takeIf { tid -> _threads.value.any { it.id == tid } } ?: return@synchronized
        val isActive = id == _activeThreadId.value
        val current = if (isActive) _activeMessages.value else loadMessagesLocked(id)
        if (current.none { it.id == itemId }) return@synchronized
        val updated = current.filterNot { it.id == itemId }
        if (isActive) _activeMessages.value = updated
        if (persist) {
            saveMessagesLocked(id, updated)
            saveIndexLocked()
        }
    }

    /**
     * Marks a backend conversation ID as owned by Team Dot (or Team Dot Voice Call)
     * so the left-side single-agent developer history drawer hides it immediately.
     */
    fun bindBackendConversation(threadId: String, backendConversationId: String) = synchronized(lock) {
        if (backendConversationId.isBlank()) return@synchronized
        val meta = _threads.value.firstOrNull { it.id == threadId } ?: return@synchronized
        if (backendConversationId in meta.boundBackendConversationIds) return@synchronized
        _threads.update { threads ->
            threads.map {
                if (it.id != threadId) it
                else it.copy(boundBackendConversationIds = it.boundBackendConversationIds + backendConversationId)
            }
        }
        _hiddenBackendConversationIds.update { it + backendConversationId }
        saveIndexLocked()
    }

    fun threadIdForBackend(id: String): String? = synchronized(lock) {
        _threads.value.firstOrNull { it.id == id || id in it.boundBackendConversationIds }?.id
    }

    fun messagesOfThread(threadId: String): List<TeamDotThreadItem> = synchronized(lock) {
        if (_activeThreadId.value == threadId) _activeMessages.value else loadMessagesLocked(threadId)
    }

    fun boundBackendConversationIds(threadId: String): Set<String> = synchronized(lock) {
        _threads.value.firstOrNull { it.id == threadId }?.boundBackendConversationIds.orEmpty()
    }

    private fun updateThreadSummaryLocked(threadId: String, item: TeamDotThreadItem) {
        val preview = when (item) {
            is TeamDotThreadItem.UserBubble -> item.text
            is TeamDotThreadItem.DotBubble -> item.text
            is TeamDotThreadItem.TopicDivider -> ""
        }.replace('\n', ' ').trim().take(60)
        val now = System.currentTimeMillis()
        _threads.update { list ->
            list.map { meta ->
                if (meta.id != threadId) meta
                else {
                    val nextTitle = if (meta.title == DEFAULT_THREAD_TITLE && item is TeamDotThreadItem.UserBubble && preview.isNotBlank()) {
                        preview.take(20)
                    } else {
                        meta.title
                    }
                    meta.copy(
                        title = nextTitle,
                        updatedAtMs = now,
                        lastPreview = preview.ifBlank { meta.lastPreview },
                    )
                }
            }.sortedByDescending { it.updatedAtMs }
        }
    }

    private fun ensureActiveThreadIdLocked(): String {
        val current = _activeThreadId.value
        if (current.isNotBlank() && _threads.value.any { it.id == current }) return current
        return createThread().id
    }

    private fun loadIndexAndActiveLocked() = synchronized(lock) {
        var loadedThreads = emptyList<TeamDotThreadMeta>()
        var savedActiveId = ""
        if (indexFile.exists()) {
            runCatching {
                val root = JSONObject(indexFile.readText(Charsets.UTF_8))
                savedActiveId = root.optString("activeThreadId", "")
                val hiddenArr = root.optJSONArray("hiddenBackendConversationIds")
                if (hiddenArr != null) {
                    for (i in 0 until hiddenArr.length()) {
                        hiddenArr.optString(i, "").takeIf { it.isNotBlank() }?.let(retiredHiddenIds::add)
                    }
                }
                val arr = root.optJSONArray("threads") ?: JSONArray()
                val parsed = ArrayList<TeamDotThreadMeta>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").ifBlank { continue }
                    val boundArr = obj.optJSONArray("boundBackendConversationIds")
                    val bound = LinkedHashSet<String>()
                    if (boundArr != null) {
                        for (j in 0 until boundArr.length()) {
                            boundArr.optString(j, "").takeIf { it.isNotBlank() }?.let(bound::add)
                        }
                    }
                    obj.optJSONObject("memberBackendConversationIds")?.let { legacyMembers ->
                        for (memberId in legacyMembers.keys()) {
                            legacyMembers.optString(memberId).takeIf { it.isNotBlank() }?.let(bound::add)
                        }
                    }
                    parsed += TeamDotThreadMeta(
                        id = id,
                        title = obj.optString("title", DEFAULT_THREAD_TITLE).ifBlank { DEFAULT_THREAD_TITLE },
                        createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                        updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis()),
                        lastPreview = obj.optString("lastPreview", ""),
                        mode = TeamDotMode.entries.firstOrNull { it.name == obj.optString("mode") }
                            ?: TeamDotMode.COORDINATOR,
                        boundBackendConversationIds = bound,
                    )
                }
                loadedThreads = parsed.sortedByDescending { it.updatedAtMs }
            }
        }

        if (loadedThreads.isEmpty()) {
            val now = System.currentTimeMillis()
            val defaultId = "dot-thread-default"
            val legacyItems = readLegacyMessagesLocked()
            val preview = legacyItems.lastOrNull()?.let {
                when (it) {
                    is TeamDotThreadItem.UserBubble -> it.text
                    is TeamDotThreadItem.DotBubble -> it.text
                    is TeamDotThreadItem.TopicDivider -> ""
                }
            }.orEmpty().replace('\n', ' ').trim().take(60)
            val meta = TeamDotThreadMeta(
                id = defaultId,
                title = DEFAULT_THREAD_TITLE,
                createdAtMs = now,
                updatedAtMs = now,
                lastPreview = preview,
            )
            _threads.value = listOf(meta)
            _activeThreadId.value = defaultId
            _activeMessages.value = legacyItems
            recomputeHiddenIdsLocked()
            saveIndexLocked()
            if (legacyItems.isNotEmpty()) {
                saveMessagesLocked(defaultId, legacyItems)
            }
        } else {
            _threads.value = loadedThreads
            val targetId = savedActiveId.takeIf { id -> loadedThreads.any { it.id == id } }
                ?: loadedThreads.first().id
            _activeThreadId.value = targetId
            _activeMessages.value = loadMessagesLocked(targetId)
            recomputeHiddenIdsLocked()
        }
    }

    private fun recomputeHiddenIdsLocked() {
        val all = LinkedHashSet<String>(retiredHiddenIds)
        _threads.value.forEach { all.addAll(it.boundBackendConversationIds) }
        _hiddenBackendConversationIds.value = all
    }

    private fun threadFile(threadId: String): File = File(threadsDir, "$threadId.json")

    private fun readLegacyMessagesLocked(): List<TeamDotThreadItem> {
        if (!legacyHistoryFile.exists()) return emptyList()
        return parseMessagesJson(runCatching { legacyHistoryFile.readText(Charsets.UTF_8) }.getOrNull())
    }

    private fun loadMessagesLocked(threadId: String): List<TeamDotThreadItem> {
        val f = threadFile(threadId)
        if (!f.exists()) return emptyList()
        return parseMessagesJson(runCatching { f.readText(Charsets.UTF_8) }.getOrNull())
    }

    private fun parseMessagesJson(raw: String?): List<TeamDotThreadItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<TeamDotThreadItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").ifBlank { continue }
                val text = obj.optString("text", "")
                val ts = obj.optLong("ts", 0L)
                when (obj.optString("type")) {
                    "user" -> {
                        val replyObj = obj.optJSONObject("replyTo")
                        val replyRef = replyObj?.let { r ->
                            val refId = r.optString("messageId", "").ifBlank { return@let null }
                            val refSnippet = r.optString("snippet", "").ifBlank { return@let null }
                            TeamDotReplyRef(
                                messageId = refId,
                                senderName = r.optString("senderName", "").ifBlank { "Dot" },
                                snippet = refSnippet,
                                groupMemberId = r.optString("groupMemberId").takeIf { it.isNotBlank() },
                                senderAgent = r.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                                    runCatching { ai.antigem.domain.model.AgentKind.valueOf(it) }.getOrNull()
                                },
                            )
                        }
                        out += TeamDotThreadItem.UserBubble(
                            id = id,
                            text = text,
                            timestampMs = ts,
                            fromVoice = obj.optBoolean("fromVoice", false),
                            replyTo = replyRef,
                        )
                    }
                    "dot" -> {
                        val failed = obj.optBoolean("failed")
                        val rawStatus = obj.optString("groupStatus", "")
                        val parsedStatus = GroupBubbleStatus.entries.firstOrNull { it.name == rawStatus }
                            ?: if (failed) GroupBubbleStatus.FAILED else GroupBubbleStatus.COMPLETED
                        // Interrupted streaming placeholders from prior app kill reconcile to ABORTED.
                        val settledStatus = if (parsedStatus == GroupBubbleStatus.STREAMING || parsedStatus == GroupBubbleStatus.QUEUED) {
                            GroupBubbleStatus.ABORTED
                        } else parsedStatus
                        out += TeamDotThreadItem.DotBubble(
                            id = id,
                            text = text,
                            timestampMs = ts,
                            isAck = obj.optBoolean("isAck", false),
                            isCallSummary = obj.optBoolean("isCallSummary", false),
                            callDurationSec = obj.optInt("callDurationSec", 0),
                            groupMemberId = obj.optString("groupMemberId").takeIf { it.isNotBlank() },
                            senderAgent = obj.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                                runCatching { ai.antigem.domain.model.AgentKind.valueOf(it) }.getOrNull()
                            },
                            senderName = obj.optString("senderName").takeIf { it.isNotBlank() },
                            groupStatus = settledStatus,
                            errorReason = obj.optString("errorReason").takeIf { it.isNotBlank() },
                            failed = failed || settledStatus == GroupBubbleStatus.FAILED,
                        )
                    }
                    "topic_divider" -> out += TeamDotThreadItem.TopicDivider(
                        id = id,
                        timestampMs = ts,
                    )
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun saveMessagesLocked(threadId: String, items: List<TeamDotThreadItem>) {
        runCatching {
            threadsDir.mkdirs()
            val arr = JSONArray()
            items.takeLast(MAX_PERSISTED_MESSAGES).forEach { item ->
                val obj = JSONObject()
                when (item) {
                    is TeamDotThreadItem.UserBubble -> {
                        obj.put("type", "user")
                        obj.put("id", item.id)
                        obj.put("text", item.text)
                        obj.put("ts", item.timestampMs)
                        obj.put("fromVoice", item.fromVoice)
                        item.replyTo?.let { r ->
                            obj.put("replyTo", JSONObject().apply {
                                put("messageId", r.messageId)
                                put("senderName", r.senderName)
                                put("snippet", r.snippet)
                                r.groupMemberId?.let { put("groupMemberId", it) }
                                r.senderAgent?.let { put("senderAgent", it.name) }
                            })
                        }
                    }
                    is TeamDotThreadItem.DotBubble -> {
                        obj.put("type", "dot")
                        obj.put("id", item.id)
                        obj.put("text", item.text)
                        obj.put("ts", item.timestampMs)
                        obj.put("isAck", item.isAck)
                        obj.put("isCallSummary", item.isCallSummary)
                        obj.put("callDurationSec", item.callDurationSec)
                        item.groupMemberId?.let { obj.put("groupMemberId", it) }
                        item.senderAgent?.let { obj.put("senderAgent", it.name) }
                        item.senderName?.let { obj.put("senderName", it) }
                        if (item.groupStatus != GroupBubbleStatus.COMPLETED) obj.put("groupStatus", item.groupStatus.name)
                        item.errorReason?.let { obj.put("errorReason", it) }
                        if (item.failed) obj.put("failed", true)
                    }
                                    is TeamDotThreadItem.TopicDivider -> {
                        obj.put("type", "topic_divider")
                        obj.put("id", item.id)
                        obj.put("ts", item.timestampMs)
                    }
                }
                arr.put(obj)
            }
            writeAtomically(threadFile(threadId), arr.toString())
        }
    }

    private fun saveIndexLocked() {
        runCatching {
            baseDir.mkdirs()
            val arr = JSONArray()
            _threads.value.forEach { meta ->
                val obj = JSONObject().apply {
                    put("id", meta.id)
                    put("title", meta.title)
                    put("createdAtMs", meta.createdAtMs)
                    put("updatedAtMs", meta.updatedAtMs)
                    put("lastPreview", meta.lastPreview)
                    put("mode", meta.mode.name)
                    put("boundBackendConversationIds", JSONArray(meta.boundBackendConversationIds.toList()))
                }
                arr.put(obj)
            }
            val hidden = LinkedHashSet<String>(retiredHiddenIds)
            _threads.value.forEach { hidden.addAll(it.boundBackendConversationIds) }
            val root = JSONObject().apply {
                put("activeThreadId", _activeThreadId.value)
                put("threads", arr)
                put("hiddenBackendConversationIds", JSONArray(hidden.toList()))
            }
            writeAtomically(indexFile, root.toString())
        }
    }

    private fun writeAtomically(target: File, content: String) {
        val parent = target.parentFile ?: return
        parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        private const val DEFAULT_THREAD_TITLE = "Dot"
        private const val MAX_PERSISTED_MESSAGES = 200

        @Volatile
        private var instance: TeamDotConversationStore? = null

        fun get(context: Context): TeamDotConversationStore =
            instance ?: synchronized(this) {
                instance ?: TeamDotConversationStore(context.applicationContext).also { instance = it }
            }
    }
}
