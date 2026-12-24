package ai.antigem.ui.team

import ai.antigem.data.agent.team.dotVisibleReply
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    val boundTeamRootIds:Set<String> = emptySet(),
)

/**
 * Dedicated local conversation & message manager for Team Dot.
 * - Stores Dot threads under `filesDir/team_dot/threads/`.
 * - Exposes [hiddenBackendConversationIds] so [ai.antigem.ui.chat.ChatViewModel.conversations]
 *   automatically filters out Dot/Voice backend sessions from the left-side dev history drawer.
 * - Migrates legacy `team_dot_history.json` into the default thread on first load.
 */
internal class TeamDotConversationStore private constructor(private val appContext: Context) {
    private val baseDir = File(appContext.filesDir, "team_dot")
    private val threadsDir = File(baseDir, "threads")
    private val indexFile = File(baseDir, "threads_index.json")
    private val legacyHistoryFile = File(appContext.filesDir, "team_dot_history.json")
    private val lock = Any()
    private val retiredHiddenIds = LinkedHashSet<String>()
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val messagesCache = HashMap<String, List<TeamDotThreadItem>>(2)
    private val dirtyThreadSnapshots = LinkedHashMap<String, List<TeamDotThreadItem>>(2)
    // Optimization only: native Rust store owns refs; touched solely by existing serial persistScope.
    private val lastIndexedAttachments = HashMap<String, List<ai.antigem.domain.model.ChatAttachment>>()
    private val lastResourceAttempt = HashMap<String, Pair<List<ai.antigem.domain.model.ChatAttachment>, Long>>()
    private var indexDirty = false
    private var persistScheduled = false

    private val _threads = MutableStateFlow<List<TeamDotThreadMeta>>(emptyList())
    val threads: StateFlow<List<TeamDotThreadMeta>> = _threads.asStateFlow()

    private val _activeThreadId = MutableStateFlow("")
    val activeThreadId: StateFlow<String> = _activeThreadId.asStateFlow()

    private val _activeMessages = MutableStateFlow<List<TeamDotThreadItem>>(emptyList())
    private var activeMessagesLoaded = true
    val activeMessages: StateFlow<List<TeamDotThreadItem>>
        get() = synchronized(lock) {
            readActiveMessagesLocked()
            _activeMessages.asStateFlow()
        }

    private val _hiddenBackendConversationIds = MutableStateFlow<Set<String>>(emptySet())
    val hiddenBackendConversationIds: StateFlow<Set<String>> = _hiddenBackendConversationIds.asStateFlow()

    init {
        loadIndexAndActiveLocked()
        warmStreamCachesAsync()
    }

    /** Returns the single persistent stream for [mode], creating it if missing. */
    fun ensureModeStream(mode: TeamDotMode = TeamDotMode.COORDINATOR): TeamDotThreadMeta = synchronized(lock) {
        val canonicalId = canonicalStreamId(mode)
        _threads.value.firstOrNull { it.id == canonicalId }?.let { return@synchronized it }
        val now = System.currentTimeMillis()
        val meta = TeamDotThreadMeta(
            id = canonicalId,
            title = DEFAULT_THREAD_TITLE,
            mode = mode,
            createdAtMs = now,
            updatedAtMs = now,
        )
        messagesCache[meta.id] = emptyList()
        _threads.update { it + meta }
        saveIndexLocked()
        saveMessagesLocked(meta.id, emptyList())
        meta
    }

    /** Switches the active single continuous stream to [mode] (Solo or Group). */
    fun switchToMode(mode: TeamDotMode): TeamDotThreadMeta = synchronized(lock) {
        val meta = ensureModeStream(mode)
        if (_activeThreadId.value != meta.id) {
            _activeThreadId.value = meta.id
            setActiveMessagesLocked(messagesOfThreadLocked(meta.id))
            saveIndexLocked()
        }
        meta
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
        messagesCache[id] = emptyList()
        if (_activeThreadId.value == id) setActiveMessagesLocked(emptyList())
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
        val current = messagesOfThreadLocked(threadId).firstOrNull { it.id == item.id } as? TeamDotThreadItem.DotBubble
            ?: return@synchronized
        val inactiveReply = current.groupStatus == GroupBubbleStatus.ABORTED && item.groupStatus == GroupBubbleStatus.ABORTED
        if (current.groupStatus == GroupBubbleStatus.STREAMING || inactiveReply) {
            upsertMessageInThreadLocked(threadId, item, persist)
        }
    }

    /**
     * Applies a coalesced batch of streaming group replies in a single StateFlow emission.
     */
    fun updateGroupReplies(threadId: String, items: List<TeamDotThreadItem.DotBubble>, persist: Boolean) = synchronized(lock) {
        if (items.isEmpty()) return@synchronized
        val id = threadId.takeIf { tid -> _threads.value.any { it.id == tid } } ?: return@synchronized
        val isActive = id == _activeThreadId.value
        val current = if (isActive) readActiveMessagesLocked() else messagesOfThreadLocked(id)
        var mutable: MutableList<TeamDotThreadItem>? = null
        var lastPersisted: TeamDotThreadItem.DotBubble? = null
        for (item in items) {
            val list = mutable ?: current
            val idx = list.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                val existing = list[idx] as? TeamDotThreadItem.DotBubble ?: continue
                val inactiveReply = existing.groupStatus == GroupBubbleStatus.ABORTED && item.groupStatus == GroupBubbleStatus.ABORTED
                if (existing.groupStatus == GroupBubbleStatus.STREAMING || inactiveReply) {
                    val target = mutable ?: current.toMutableList().also { mutable = it }
                    target[idx] = item
                    lastPersisted = item
                }
            }
        }
        val updated = mutable ?: return@synchronized
        messagesCache[id] = updated
        if (isActive) _activeMessages.value = updated
        if (persist && lastPersisted != null) {
            updateThreadSummaryLocked(id, lastPersisted)
            saveMessagesLocked(id, updated)
            saveIndexLocked()
        }
    }

    private fun appendMessageToThreadLocked(threadId: String, item: TeamDotThreadItem) {
        val isActive = threadId == _activeThreadId.value
        val updated = if (isActive) {
            (readActiveMessagesLocked() + item).takeLast(MAX_PERSISTED_MESSAGES)
        } else {
            (messagesOfThreadLocked(threadId) + item).takeLast(MAX_PERSISTED_MESSAGES)
        }
        messagesCache[threadId] = updated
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
        val current = if (isActive) readActiveMessagesLocked() else messagesOfThreadLocked(threadId)
        val idx = current.indexOfFirst { it.id == item.id }
        val updated = if (idx >= 0) {
            current.toMutableList().also { it[idx] = item }
        } else {
            (current + item).takeLast(MAX_PERSISTED_MESSAGES)
        }
        messagesCache[threadId] = updated
        if (isActive) _activeMessages.value = updated
        if (persist) {
            updateThreadSummaryLocked(threadId, item)
            saveMessagesLocked(threadId, updated)
            saveIndexLocked()
        }
    }

    fun removeMessage(threadId: String, itemId: String, persist: Boolean = false) = synchronized(lock) {
        val id = threadId.takeIf { tid -> _threads.value.any { it.id == tid } } ?: return@synchronized
        val isActive = id == _activeThreadId.value
        val current = if (isActive) readActiveMessagesLocked() else messagesOfThreadLocked(id)
        if (current.none { it.id == itemId }) return@synchronized
        val updated = current.filterNot { it.id == itemId }
        messagesCache[id] = updated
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
        ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(appContext).register(backendConversationId)
        saveIndexLocked()
    }

    fun bindTeamRoot(threadId:String,rootId:String)=synchronized(lock){
        if(rootId.isBlank())return@synchronized
        val meta=_threads.value.firstOrNull{it.id==threadId} ?: return@synchronized
        if(rootId in meta.boundTeamRootIds)return@synchronized
        _threads.update{it.map{row->if(row.id==threadId)row.copy(boundTeamRootIds=row.boundTeamRootIds+rootId)else row}}
        saveIndexLocked()
    }
    fun threadIdForBackend(id: String): String? = synchronized(lock) {
        _threads.value.firstOrNull { it.id == id || id in it.boundBackendConversationIds || id in it.boundTeamRootIds }?.id
    }

    fun messagesOfThread(threadId: String): List<TeamDotThreadItem> = synchronized(lock) {
        if (_activeThreadId.value == threadId) readActiveMessagesLocked() else messagesOfThreadLocked(threadId)
    }

    private fun messagesOfThreadLocked(threadId: String): List<TeamDotThreadItem> {
        messagesCache[threadId]?.let { return it }
        val loaded = loadMessagesLocked(threadId)
        messagesCache[threadId] = loaded
        return loaded
    }

    fun boundBackendConversationIds(threadId: String): Set<String> = synchronized(lock) {
        _threads.value.firstOrNull { it.id == threadId }?.boundBackendConversationIds.orEmpty()
    }

    private fun updateThreadSummaryLocked(threadId: String, item: TeamDotThreadItem) {
        val preview = when (item) {
            is TeamDotThreadItem.UserBubble -> item.text
            is TeamDotThreadItem.DotBubble -> item.text
            is TeamDotThreadItem.TopicDivider -> ""
            is TeamDotThreadItem.SystemNotice -> ""
        }.replace('\n', ' ').trim().take(60)
        val now = System.currentTimeMillis()
        _threads.update { list ->
            list.map { meta ->
                if (meta.id != threadId) meta
                else meta.copy(
                    updatedAtMs = now,
                    lastPreview = preview.ifBlank { meta.lastPreview },
                )
            }
        }
    }

    private fun ensureActiveThreadIdLocked(): String {
        val current = _activeThreadId.value
        if (current.isNotBlank() && _threads.value.any { it.id == current }) return current
        return switchToMode(TeamDotMode.COORDINATOR).id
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
                        boundTeamRootIds=obj.optJSONArray("boundTeamRootIds")?.let{a->(0 until a.length()).mapNotNull{a.optString(it).takeIf(String::isNotBlank)}.toSet()}.orEmpty(),
                    )
                }
                loadedThreads = parsed.sortedByDescending { it.updatedAtMs }
            }
        }

        val activeMode = loadedThreads.firstOrNull { it.id == savedActiveId }?.mode
            ?: TeamDotMode.COORDINATOR
        val now = System.currentTimeMillis()
        if (loadedThreads.isEmpty()) {
            val legacyItems = readLegacyMessagesLocked().takeLast(MAX_PERSISTED_MESSAGES)
            val soloMeta = TeamDotThreadMeta(
                id = SOLO_STREAM_ID,
                title = DEFAULT_THREAD_TITLE,
                mode = TeamDotMode.COORDINATOR,
                createdAtMs = now,
                updatedAtMs = now,
                lastPreview = previewOf(legacyItems.lastOrNull()),
            )
            val groupMeta = TeamDotThreadMeta(
                id = GROUP_STREAM_ID,
                title = DEFAULT_THREAD_TITLE,
                mode = TeamDotMode.GROUP_CHAT,
                createdAtMs = now,
                updatedAtMs = now,
            )
            _threads.value = listOf(soloMeta, groupMeta)
            _activeThreadId.value = SOLO_STREAM_ID
            messagesCache[SOLO_STREAM_ID] = legacyItems
            messagesCache[GROUP_STREAM_ID] = emptyList()
            _activeMessages.value = legacyItems
            recomputeHiddenIdsLocked()
            saveIndexLocked()
            if (legacyItems.isNotEmpty()) {
                saveMessagesLocked(SOLO_STREAM_ID, legacyItems)
            }
        } else {
            val needsCollapse = loadedThreads.size != 2 ||
                loadedThreads.none { it.id == SOLO_STREAM_ID } ||
                loadedThreads.none { it.id == GROUP_STREAM_ID }
            if (needsCollapse) {
                val mergedStreams = ArrayList<TeamDotThreadMeta>(2)
                val obsoleteFiles = ArrayList<File>()
                val mergedMessagesByStream = HashMap<String, List<TeamDotThreadItem>>(2)
                for (mode in listOf(TeamDotMode.COORDINATOR, TeamDotMode.GROUP_CHAT)) {
                    val canonicalId = canonicalStreamId(mode)
                    val group = loadedThreads.filter { it.mode == mode }
                    if (group.isEmpty()) {
                        mergedStreams += TeamDotThreadMeta(
                            id = canonicalId,
                            title = DEFAULT_THREAD_TITLE,
                            mode = mode,
                            createdAtMs = now,
                            updatedAtMs = now,
                        )
                        mergedMessagesByStream[canonicalId] = emptyList()
                    } else {
                        val allMsgs = group.flatMap { loadMessagesLocked(it.id) }
                            .distinctBy { it.id }
                            .sortedBy { it.timestampMs }
                            .takeLast(MAX_PERSISTED_MESSAGES)
                        val bound = LinkedHashSet<String>()
                        group.forEach { bound.addAll(it.boundBackendConversationIds) }
                        mergedStreams += TeamDotThreadMeta(
                            id = canonicalId,
                            title = DEFAULT_THREAD_TITLE,
                            mode = mode,
                            createdAtMs = group.minOf { it.createdAtMs },
                            updatedAtMs = group.maxOf { it.updatedAtMs },
                            lastPreview = previewOf(allMsgs.lastOrNull()),
                            boundBackendConversationIds = bound,
                            boundTeamRootIds = group.flatMap{it.boundTeamRootIds}.toSet(),
                        )
                        mergedMessagesByStream[canonicalId] = allMsgs
                        group.filter { it.id != canonicalId }.forEach { obsoleteFiles += threadFile(it.id) }
                    }
                }
                val targetId = canonicalStreamId(activeMode)
                _threads.value = mergedStreams
                _activeThreadId.value = targetId
                mergedMessagesByStream.forEach { (sid, msgs) -> messagesCache[sid] = msgs }
                _activeMessages.value = mergedMessagesByStream[targetId].orEmpty()
                recomputeHiddenIdsLocked()
                mergedMessagesByStream.forEach { (sid, msgs) -> saveMessagesLocked(sid, msgs) }
                saveIndexLocked()
                obsoleteFiles.forEach { runCatching { it.delete() } }
            } else {
                _threads.value = loadedThreads
                val targetId = canonicalStreamId(activeMode)
                _activeThreadId.value = targetId
                // The developer history only needs the index and its isolation IDs at startup.
                activeMessagesLoaded = false
                recomputeHiddenIdsLocked()
            }
        }
    }

    private fun previewOf(item: TeamDotThreadItem?): String = when (item) {
        is TeamDotThreadItem.UserBubble -> item.text
        is TeamDotThreadItem.DotBubble -> item.text
        is TeamDotThreadItem.TopicDivider, is TeamDotThreadItem.SystemNotice, null -> ""
    }.replace('\n', ' ').trim().take(60)

    private fun recomputeHiddenIdsLocked() {
        val all = LinkedHashSet<String>(retiredHiddenIds)
        _threads.value.forEach { all.addAll(it.boundBackendConversationIds) }
        _hiddenBackendConversationIds.value = all
        if (all.isNotEmpty()) {
            ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(appContext).registerAll(all)
        }
    }

    private fun threadFile(threadId: String): File = File(threadsDir, "$threadId.json")

    private fun readLegacyMessagesLocked(): List<TeamDotThreadItem> {
        if (!legacyHistoryFile.exists()) return emptyList()
        return parseMessagesJson(runCatching { legacyHistoryFile.readText(Charsets.UTF_8) }.getOrNull())
    }

    private fun readActiveMessagesLocked(): List<TeamDotThreadItem> {
        if (!activeMessagesLoaded) setActiveMessagesLocked(messagesOfThreadLocked(_activeThreadId.value))
        return _activeMessages.value
    }

    private fun setActiveMessagesLocked(messages: List<TeamDotThreadItem>) {
        activeMessagesLoaded = true
        _activeMessages.value = messages
    }

    private fun warmStreamCachesAsync() {
        persistScope.launch {
            val idsToWarm = synchronized(lock) {
                listOf(SOLO_STREAM_ID, GROUP_STREAM_ID).filter { it !in messagesCache }
            }
            for (streamId in idsToWarm) {
                val loaded = loadMessagesLocked(streamId)
                synchronized(lock) {
                    if (streamId !in messagesCache) {
                        messagesCache[streamId] = loaded
                        if (_activeThreadId.value == streamId && !activeMessagesLoaded) {
                            setActiveMessagesLocked(loaded)
                        }
                    }
                }
            }
        }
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
                        val attArr = obj.optJSONArray("attachments")
                        val attachments = if (attArr != null) {
                            buildList(attArr.length()) {
                                for (j in 0 until attArr.length()) {
                                    val a = attArr.optJSONObject(j) ?: continue
                                    val attId = a.optString("id", "").ifBlank { continue }
                                    add(
                                        TeamDotAttachment(
                                            id = attId,
                                            name = a.optString("name", "attachment"),
                                            path = a.optString("path", ""),
                                            isImage = a.optBoolean("isImage", false),
                                            localUri = a.optString("localUri").takeIf { it.isNotBlank() },
                                            size = a.optLong("size", 0L),
                                            mimeType = a.optString("mimeType").takeIf { it.isNotBlank() },
                                            reference = a.optBoolean("reference", false),
                                        )
                                    )
                                }
                            }
                        } else emptyList()
                        out += TeamDotThreadItem.UserBubble(
                            id = id,
                            text = text,
                            timestampMs = ts,
                            fromVoice = obj.optBoolean("fromVoice", false),
                            replyTo = replyRef,
                            attachments = attachments,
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
                            text = dotVisibleReply(text),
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
                            errorReason = dotVisibleReply(obj.optString("errorReason")).takeIf { it.isNotBlank() },
                            failed = failed || settledStatus == GroupBubbleStatus.FAILED,
                            replyTo = obj.optJSONObject("replyTo")?.let { r ->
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
                            },
                        )
                    }
                    "topic_divider" -> out += TeamDotThreadItem.TopicDivider(
                        id = id,
                        timestampMs = ts,
                    )
                    "system_notice" -> {
                        val rawKind = obj.optString("kind", "")
                        val kind = SystemNoticeKind.entries.firstOrNull { it.name == rawKind }
                            ?: SystemNoticeKind.INFO
                        if (text.isNotBlank()) {
                            out += TeamDotThreadItem.SystemNotice(
                                id = id,
                                timestampMs = ts,
                                text = text,
                                kind = kind,
                            )
                        }
                    }
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private data class IndexSnapshot(
        val activeThreadId: String,
        val threads: List<TeamDotThreadMeta>,
        val hiddenIds: Set<String>,
    )

    private fun saveMessagesLocked(threadId: String, items: List<TeamDotThreadItem>) {
        dirtyThreadSnapshots[threadId] = items.takeLast(MAX_PERSISTED_MESSAGES)
        scheduleFlushLocked()
    }

    private fun saveIndexLocked() {
        indexDirty = true
        scheduleFlushLocked()
    }

    private fun scheduleFlushLocked() {
        if (persistScheduled) return
        persistScheduled = true
        persistScope.launch {
            flushPendingWrites()
        }
    }

    private fun flushPendingWrites() {
        while (true) {
            val threadBatch: List<Pair<String, List<TeamDotThreadItem>>>
            val indexSnap: IndexSnapshot?
            synchronized(lock) {
                if (dirtyThreadSnapshots.isEmpty() && !indexDirty) {
                    persistScheduled = false
                    return
                }
                threadBatch = dirtyThreadSnapshots.entries.map { it.key to it.value }
                dirtyThreadSnapshots.clear()
                indexSnap = if (indexDirty) {
                    indexDirty = false
                    val threadsSnapshot = _threads.value
                    val hidden = LinkedHashSet<String>(retiredHiddenIds)
                    threadsSnapshot.forEach { hidden.addAll(it.boundBackendConversationIds) }
                    IndexSnapshot(
                        activeThreadId = _activeThreadId.value,
                        threads = threadsSnapshot,
                        hiddenIds = hidden,
                    )
                } else null
            }
            for ((threadId, items) in threadBatch) {
                writeMessagesSnapshot(threadId, items)
            }
            if (indexSnap != null) {
                writeIndexSnapshot(indexSnap)
            }
        }
    }

    private fun writeMessagesSnapshot(threadId: String, items: List<TeamDotThreadItem>) {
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
                        if (item.attachments.isNotEmpty()) {
                            obj.put("attachments", JSONArray().apply {
                                item.attachments.forEach { a ->
                                    put(JSONObject().apply {
                                        put("id", a.id)
                                        put("name", a.name)
                                        if (a.path.isNotBlank()) put("path", a.path)
                                        if (a.isImage) put("isImage", true)
                                        a.localUri?.let { put("localUri", it) }
                                        if (a.size > 0L) put("size", a.size)
                                        a.mimeType?.let { put("mimeType", it) }
                                        if (a.reference) put("reference", true)
                                    })
                                }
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
                    is TeamDotThreadItem.TopicDivider -> {
                        obj.put("type", "topic_divider")
                        obj.put("id", item.id)
                        obj.put("ts", item.timestampMs)
                    }
                    is TeamDotThreadItem.SystemNotice -> {
                        obj.put("type", "system_notice")
                        obj.put("id", item.id)
                        obj.put("ts", item.timestampMs)
                        obj.put("text", item.text)
                        if (item.kind != SystemNoticeKind.INFO) obj.put("kind", item.kind.name)
                    }
                }
                arr.put(obj)
            }
            val files = ai.antigem.data.files.AttachedFiles
            val newAttachments = items.takeLast(MAX_PERSISTED_MESSAGES).filterIsInstance<TeamDotThreadItem.UserBubble>()
                .flatMap { it.attachments }.map { a -> ai.antigem.domain.model.ChatAttachment(
                    id=a.id, name=a.name, path=a.path, isImage=a.isImage, localUri=a.localUri,
                    size=a.size, mimeType=a.mimeType, reference=a.reference,
                ) }.distinct()
            val attempt = lastResourceAttempt[threadId]
            val now = android.os.SystemClock.elapsedRealtime()
            val changed = lastIndexedAttachments[threadId] != newAttachments &&
                (attempt == null || attempt.first != newAttachments || now - attempt.second >= 60_000L)
            val mode = synchronized(lock) { _threads.value.firstOrNull { it.id == threadId }?.mode }
            val owner = files.teamResourceOwner(threadId, mode == TeamDotMode.GROUP_CHAT)
            val txn = if (changed && mode != null) UUID.randomUUID().toString() else null
            if (txn != null) lastResourceAttempt[threadId] = newAttachments to now
            val staged = txn != null && runCatching { files.stageCopies(appContext, owner, txn, newAttachments) }
                .onFailure { android.util.Log.e("AgclioResources", "Could not stage Dot resources", it) }.isSuccess
            // Product history must survive index failure; pending/draft holds and persisted history protect physical copies.
            writeAtomically(threadFile(threadId), arr.toString())
            if (staged && txn != null) runCatching {
                files.replaceCopies(appContext, owner, txn, newAttachments)
                lastIndexedAttachments[threadId] = newAttachments
                lastResourceAttempt.remove(threadId)
            }.onFailure { android.util.Log.e("AgclioResources", "Could not commit Dot resources", it) }
        }
    }

    private fun writeIndexSnapshot(snap: IndexSnapshot) {
        runCatching {
            baseDir.mkdirs()
            val arr = JSONArray()
            snap.threads.forEach { meta ->
                val obj = JSONObject().apply {
                    put("id", meta.id)
                    put("title", meta.title)
                    put("createdAtMs", meta.createdAtMs)
                    put("updatedAtMs", meta.updatedAtMs)
                    put("lastPreview", meta.lastPreview)
                    put("mode", meta.mode.name)
                    put("boundBackendConversationIds", JSONArray(meta.boundBackendConversationIds.toList()))
                    put("boundTeamRootIds",JSONArray(meta.boundTeamRootIds.toList()))
                }
                arr.put(obj)
            }
            val root = JSONObject().apply {
                put("activeThreadId", snap.activeThreadId)
                put("threads", arr)
                put("hiddenBackendConversationIds", JSONArray(snap.hiddenIds.toList()))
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
        private const val SOLO_STREAM_ID = "dot-stream-solo"
        private const val GROUP_STREAM_ID = "dot-stream-group"
        private const val MAX_PERSISTED_MESSAGES = 500

        private fun canonicalStreamId(mode: TeamDotMode): String = when (mode) {
            TeamDotMode.COORDINATOR -> SOLO_STREAM_ID
            TeamDotMode.GROUP_CHAT -> GROUP_STREAM_ID
        }

        @Volatile
        private var instance: TeamDotConversationStore? = null

        fun get(context: Context): TeamDotConversationStore =
            instance ?: synchronized(this) {
                instance ?: TeamDotConversationStore(context.applicationContext).also { instance = it }
            }
    }
}
