package com.agclio.ui.team

import com.agclio.data.agent.team.dotVisibleReply
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localTeamHosts
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    val presetId: String = "",
    val avatarEmoji: String = "",
    val boundBackendConversationIds: Set<String> = emptySet(),
    val boundTeamRootIds: Set<String> = emptySet(),
)

/**
 * Dedicated local conversation & message manager for Team Dot.
 * - Stores Dot threads under `filesDir/team_dot/threads/`.
 * - Exposes [hiddenBackendConversationIds] so [com.agclio.ui.chat.ChatViewModel.conversations]
 *   automatically filters out Dot/Voice backend sessions from the left-side dev history drawer.
 */
internal class TeamDotConversationStore private constructor(private val appContext: Context) {
    private val baseDir = File(appContext.filesDir, "team_dot")
    private val threadsDir = File(baseDir, "threads")
    private val indexFile = File(baseDir, "threads_index.json")
    private val lock = Any()
    private val retiredHiddenIds = LinkedHashSet<String>()
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val messagesCache = HashMap<String, List<TeamDotThreadItem>>(2)
    private val dirtyThreadSnapshots = LinkedHashMap<String, List<TeamDotThreadItem>>(2)
    private val dirtyMessageIntents = LinkedHashMap<String, MutableList<DotHistoryIntent>>(2)
    private val journal = DotHistoryJournal()
    private val groupProjection = GroupQueueProjection()
    val groupQueueUpdates = groupProjection.groupQueueUpdates
    fun groupSyncedWith(roomId: String, host: Any) = groupProjection.syncedWith(roomId, host)
    fun groupCommittedMessage(roomId: String) = groupProjection.committedMessage(roomId)
    fun groupHasPending(roomId: String) = groupProjection.hasPending(roomId)
    fun updateGroupPending(roomId: String, host: Any, revision: Long, pending: Boolean) =
        groupProjection.updatePending(roomId, host, revision, pending)

    fun readGroupWave(id: String): JSONObject? = readGroupWavePayload(appContext, id)
    fun removeGroupWavePayload(id: String) = deleteGroupWavePayload(appContext, id)

    fun enqueueGroupWave(roomId: String, user: TeamDotThreadItem.UserBubble, payload: GroupWavePayload, visible: Boolean) = synchronized(lock) {
        if (_threads.value.none { it.id == roomId }) return@synchronized
        val intent = DotHistoryIntent.EnqueueGroup(user, payload, visible)
        if (visible) appendMessageToThreadLocked(roomId, user, intent)
        else saveMessagesLocked(roomId, messagesOfThreadLocked(roomId), intent)
    }

    fun cancelGroupWaves(roomId: String) = synchronized(lock) {
        saveMessagesLocked(roomId, messagesOfThreadLocked(roomId), DotHistoryIntent.CancelGroup)
    }
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)
    private val syncKeys = linkedSetOf<String?>()
    private val resourceMutex = Mutex()
    private lateinit var lastIndexIntent: JSONObject
    private var dirtyIndexBase: JSONObject? = null
    // Optimization only: native Rust store owns refs; touched solely by existing serial persistScope.
    private val lastIndexedAttachments = HashMap<String, List<com.agclio.domain.model.ChatAttachment>>()
    private val lastResourceAttempt = HashMap<String, Pair<List<com.agclio.domain.model.ChatAttachment>, Long>>()
    private var indexDirty = false
    private var persistScheduled = false

    private val _threads = MutableStateFlow<List<TeamDotThreadMeta>>(emptyList())
    val threads: StateFlow<List<TeamDotThreadMeta>> = _threads.asStateFlow()

    private val _activeThreadId = MutableStateFlow("")
    val activeThreadId: StateFlow<String> = _activeThreadId.asStateFlow()

    private val _activeRoom = MutableStateFlow(DotRoomTimeline("", emptyList()))
    private var activeMessagesLoaded = true
    val activeRoom: StateFlow<DotRoomTimeline>
        get() = synchronized(lock) {
            readActiveMessagesLocked()
            _activeRoom.asStateFlow()
        }

    private val _hiddenBackendConversationIds = MutableStateFlow<Set<String>>(emptySet())
    val hiddenBackendConversationIds: StateFlow<Set<String>> = _hiddenBackendConversationIds.asStateFlow()

    init {
        loadIndexAndActiveLocked()
        lastIndexIntent = encodeIndex(indexSnapshotLocked())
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
        meta
    }

    /** Switches the active room to [roomId] if it exists. */
    fun switchToRoom(roomId: String): TeamDotThreadMeta? = synchronized(lock) {
        val target = _threads.value.firstOrNull { it.id == roomId } ?: return@synchronized null
        if (_activeThreadId.value != target.id) {
            _activeThreadId.value = target.id
            setActiveMessagesLocked(messagesOfThreadLocked(target.id))
            saveIndexLocked()
        }
        target
    }

    /** Creates a new Dot room (group or solo) and returns its metadata. */
    fun createRoom(
        title: String,
        mode: TeamDotMode,
        presetId: String = "",
        avatarEmoji: String = "",
        explicitId: String? = null,
    ): TeamDotThreadMeta = synchronized(lock) {
        val id = explicitId?.takeIf { it.isNotBlank() } ?: "dot-room-${UUID.randomUUID().toString().take(8)}"
        _threads.value.firstOrNull { it.id == id }?.let { return@synchronized it }
        val now = System.currentTimeMillis()
        val meta = TeamDotThreadMeta(
            id = id,
            title = title.trim().ifBlank { DEFAULT_THREAD_TITLE },
            createdAtMs = now,
            updatedAtMs = now,
            mode = mode,
            presetId = presetId.trim(),
            avatarEmoji = avatarEmoji.trim(),
        )
        messagesCache[meta.id] = emptyList()
        _threads.update { listOf(meta) + it }
        saveIndexLocked()
        meta
    }

    /** Finds or creates a dedicated room for [preset] (e.g., VIDEO_TEAM or NOVEL_TEAM). */
    fun ensurePresetRoom(
        preset: TeamDotGroupPreset,
        defaultTitle: String,
        defaultAvatar: String,
    ): Pair<TeamDotThreadMeta, Boolean> = synchronized(lock) {
        val existing = _threads.value.firstOrNull {
            it.mode == TeamDotMode.GROUP_CHAT &&
                TeamDotGroupPreset.fromId(it.presetId) == preset
        }
        if (existing != null) return@synchronized existing to false
        val id = when (preset) {
            TeamDotGroupPreset.VIDEO_TEAM -> VIDEO_ROOM_ID
            TeamDotGroupPreset.NOVEL_TEAM -> NOVEL_ROOM_ID
            TeamDotGroupPreset.GENERAL -> GROUP_STREAM_ID
        }
        val created = createRoom(
            title = defaultTitle,
            mode = TeamDotMode.GROUP_CHAT,
            presetId = preset.id,
            avatarEmoji = defaultAvatar,
            explicitId = id,
        )
        created to true
    }

    /** Updates display metadata (title, avatar, preset) for an existing room. */
    fun updateRoomMeta(
        roomId: String,
        title: String? = null,
        avatarEmoji: String? = null,
        presetId: String? = null,
    ) = synchronized(lock) {
        var changed = false
        _threads.update { list ->
            list.map { meta ->
                if (meta.id != roomId) meta
                else {
                    val next = meta.copy(
                        title = title?.trim()?.takeIf { it.isNotBlank() } ?: meta.title,
                        avatarEmoji = avatarEmoji?.trim() ?: meta.avatarEmoji,
                        presetId = presetId?.trim() ?: meta.presetId,
                    )
                    if (next != meta) changed = true
                    next
                }
            }
        }
        if (changed) saveIndexLocked()
    }

    /** Switches the active room to the most recent room matching [mode] (creating canonical stream if missing). */
    fun switchToMode(mode: TeamDotMode): TeamDotThreadMeta = synchronized(lock) {
        val preferred = _threads.value
            .filter { it.mode == mode }
            .maxByOrNull { it.updatedAtMs }
            ?: ensureModeStream(mode)
        if (_activeThreadId.value != preferred.id) {
            _activeThreadId.value = preferred.id
            setActiveMessagesLocked(messagesOfThreadLocked(preferred.id))
            saveIndexLocked()
        }
        preferred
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
        saveMessagesLocked(id, emptyList(), DotHistoryIntent.Clear)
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

    private fun appendMessageToThreadLocked(threadId: String, item: TeamDotThreadItem, intent: DotHistoryIntent = DotHistoryIntent.Upsert(item)) {
        val isActive = threadId == _activeThreadId.value
        val updated = if (isActive) {
            (readActiveMessagesLocked() + item).takeLast(MAX_PERSISTED_MESSAGES)
        } else {
            (messagesOfThreadLocked(threadId) + item).takeLast(MAX_PERSISTED_MESSAGES)
        }
        messagesCache[threadId] = updated
        if (isActive) setActiveMessagesLocked(updated)
        updateThreadSummaryLocked(threadId, item)
        saveMessagesLocked(threadId, updated, intent)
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
        if (isActive) setActiveMessagesLocked(updated)
        if (persist) {
            updateThreadSummaryLocked(threadId, item)
            saveMessagesLocked(threadId, updated, DotHistoryIntent.Upsert(item))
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
        if (isActive) setActiveMessagesLocked(updated)
        if (persist) {
            saveMessagesLocked(id, updated, DotHistoryIntent.Remove(itemId))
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
        com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(appContext).register(backendConversationId)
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
        val now = System.currentTimeMillis()
        _threads.value = TeamDotMode.entries.map { mode ->
            TeamDotThreadMeta(
                id = canonicalStreamId(mode),
                title = DEFAULT_THREAD_TITLE,
                mode = mode,
                createdAtMs = now,
                updatedAtMs = now,
            )
        }
        _activeThreadId.value = SOLO_STREAM_ID
        (journal.cached(indexFile) as? JSONObject)?.let { applyLoadedIndexJsonLocked(it) }
        // The developer history only needs the index and its isolation IDs at startup.
        activeMessagesLoaded = false
        recomputeHiddenIdsLocked()
    }

    private fun recomputeHiddenIdsLocked() {
        val all = LinkedHashSet<String>(retiredHiddenIds)
        _threads.value.forEach { all.addAll(it.boundBackendConversationIds) }
        _hiddenBackendConversationIds.value = all
        if (all.isNotEmpty()) {
            com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(appContext).registerAll(all)
        }
    }

    private fun threadFile(threadId: String): File = File(threadsDir, "$threadId.json")

    private fun readActiveMessagesLocked(): List<TeamDotThreadItem> {
        if (!activeMessagesLoaded) setActiveMessagesLocked(messagesOfThreadLocked(_activeThreadId.value))
        return _activeRoom.value.messages
    }

    private fun setActiveMessagesLocked(messages: List<TeamDotThreadItem>) {
        activeMessagesLoaded = true
        _activeRoom.value = DotRoomTimeline(_activeThreadId.value, messages)
    }

    private fun warmStreamCachesAsync() {
        // Local cached projection is immediately readable. Only an already published
        // bridge connection triggers reconciliation; opening history never wakes a CLI.
        persistScope.launch {
            val allIds = synchronized(lock) {
                val ids = (_threads.value.map { it.id } + listOf(SOLO_STREAM_ID, GROUP_STREAM_ID)).distinct()
                for (id in ids) {
                    if (id !in messagesCache) messagesCache[id] = loadMessagesLocked(id)
                }
                ids
            }
            requestHistorySync(null, *allIds.toTypedArray())
        }
        persistScope.launch {
            RustPublicServices.localTeamHosts.collect { host ->
                if (host != null) {
                    val allIds = synchronized(lock) {
                        if (dirtyThreadSnapshots.isNotEmpty() || indexDirty) scheduleFlushLocked()
                        (_threads.value.map { it.id } + listOf(SOLO_STREAM_ID, GROUP_STREAM_ID)).distinct()
                    }
                    requestHistorySync(null, *allIds.toTypedArray())
                }
            }
        }
        persistScope.launch {
            for (request in syncRequests) syncHistory()
        }
    }

    private fun requestHistorySync(vararg keys: String?) {
        synchronized(lock) { syncKeys.addAll(keys) }
        syncRequests.trySend(Unit)
    }

    private suspend fun syncHistory() {
        val host = RustPublicServices.localTeamHosts.value ?: return
        val keys = synchronized(lock) { syncKeys.toList().also { syncKeys.clear() } }
        suspend fun sync(file: File, threadId: String?): Any? {
            var latestEnqueue: String? = null
            while (RustPublicServices.localTeamHosts.value === host) {
                val pending = journal.capture(file, threadId == null)
                val body = JSONObject().put("action", "sync_history")
                    .put("writer", pending.writer).put("changes", pending.changes)
                threadId?.let { body.put("thread_id", it) }
                val result = RustPublicServices.teamControlDotStore(appContext, body, host)
                    ?.takeIf { it.optBoolean("ok", false) && it.has("value") && it.has("accepted") }
                    ?: return null
                if (RustPublicServices.localTeamHosts.value !== host) return null
                val accepted = result.optLong("accepted", -1)
                val lastSent = pending.changes.optJSONObject(pending.changes.length() - 1)?.optLong("seq") ?: 0L
                if (accepted < lastSent) return null
                val ack = journal.acknowledge(file, pending.writer, accepted, result.get("value"))
                    ?: return null
                if (threadId != null) {
                    val hasPending = result.optBoolean("groupPending")
                    updateGroupPending(threadId, host, result.optLong("queueRevision", -1L), hasPending)
                    val settledPayloads = result.optJSONArray("terminalPayloads")
                    for (i in 0 until (settledPayloads?.length() ?: 0)) {
                        settledPayloads?.optString(i)?.takeIf(String::isNotBlank)?.let(::removeGroupWavePayload)
                    }
                    (0 until pending.changes.length()).mapNotNull { pending.changes.optJSONObject(it) }
                        .lastOrNull { it.optString("kind") == "enqueue_group" }?.optJSONObject("item")?.optString("id")
                        ?.let { latestEnqueue = it }
                    // Restore only after the whole APP journal (including a prior cancel) is acknowledged.
                    if (!ack.more) {
                        groupProjection.acknowledged(threadId, host, hasPending, latestEnqueue)
                    }
                }
                if (!ack.more) return ack.value
            }
            return null
        }
        for (id in keys) {
            val selectionBeforeSync = synchronized(lock) { _activeThreadId.value }
            val value = try { sync(if (id == null) indexFile else threadFile(id), id) }
            catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                android.util.Log.e("AgclioDotHistory", "Dot history sync remains pending", failure)
                null
            }
            if (value == null || RustPublicServices.localTeamHosts.value !== host) {
                // No timer, no automatic wake; reconnect/new writes retry the retained outbox.
                synchronized(lock) { syncKeys.add(id) }
                continue
            }
            if (id == null) {
                (value as? JSONObject)?.let { index ->
                    synchronized(lock) {
                        if (!indexDirty) {
                            val previous = _activeThreadId.value
                            val newerSelection = previous.takeIf { it != selectionBeforeSync }
                            applyLoadedIndexJsonLocked(index, newerSelection)
                            lastIndexIntent = encodeIndex(indexSnapshotLocked())
                            if (previous != _activeThreadId.value) {
                                setActiveMessagesLocked(messagesOfThreadLocked(_activeThreadId.value))
                            }
                        }
                    }
                }
            } else {
                val loaded = parseMessagesJson((value as? JSONArray)?.toString() ?: continue)
                persistScope.launch { resourceMutex.withLock { updateMessageResources(id, loaded) } }
                synchronized(lock) {
                    // Do not replace live transient replies or a mutation awaiting the disk flush.
                    if (id !in dirtyThreadSnapshots && messagesCache[id].orEmpty().none {
                            it is TeamDotThreadItem.DotBubble && it.groupStatus in setOf(GroupBubbleStatus.STREAMING, GroupBubbleStatus.QUEUED)
                        }) {
                        messagesCache[id] = loaded
                        if (_activeThreadId.value == id) setActiveMessagesLocked(loaded)
                    }
                }
            }
        }
    }

    private fun applyLoadedIndexJsonLocked(root: JSONObject, preserveActiveId: String? = null) = synchronized(lock) {
        val savedActiveId = preserveActiveId ?: root.optString("activeThreadId", "")
        val hiddenArr = root.optJSONArray("hiddenBackendConversationIds")
        if (hiddenArr != null) {
            for (i in 0 until hiddenArr.length()) {
                hiddenArr.optString(i, "").takeIf { it.isNotBlank() }?.let(retiredHiddenIds::add)
            }
        }
        val arr = root.optJSONArray("threads") ?: return@synchronized
        val parsed = ArrayList<TeamDotThreadMeta>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            if (id.isBlank()) continue
            val mode = when (id) {
                SOLO_STREAM_ID -> TeamDotMode.COORDINATOR
                GROUP_STREAM_ID -> TeamDotMode.GROUP_CHAT
                else -> runCatching { TeamDotMode.valueOf(obj.optString("mode", "")) }.getOrNull() ?: continue
            }
            val boundArr = obj.optJSONArray("boundBackendConversationIds")
            val bound = LinkedHashSet<String>()
            if (boundArr != null) {
                for (j in 0 until boundArr.length()) {
                    boundArr.optString(j, "").takeIf { it.isNotBlank() }?.let(bound::add)
                }
            }
            parsed += TeamDotThreadMeta(
                id = id,
                title = obj.optString("title", DEFAULT_THREAD_TITLE).ifBlank { DEFAULT_THREAD_TITLE },
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis()),
                lastPreview = obj.optString("lastPreview", ""),
                mode = mode,
                presetId = obj.optString("presetId", "").trim(),
                avatarEmoji = obj.optString("avatarEmoji", "").trim(),
                boundBackendConversationIds = bound,
                boundTeamRootIds = obj.optJSONArray("boundTeamRootIds")?.let { a ->
                    (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }.toSet()
                }.orEmpty(),
            )
        }
        if (parsed.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val byId = LinkedHashMap<String, TeamDotThreadMeta>()
            parsed.forEach { byId[it.id] = it }
            for (mode in TeamDotMode.entries) {
                val id = canonicalStreamId(mode)
                if (id !in byId) {
                    byId[id] = TeamDotThreadMeta(
                        id = id,
                        title = DEFAULT_THREAD_TITLE,
                        mode = mode,
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                }
            }
            _threads.value = byId.values.sortedByDescending { it.updatedAtMs }
            if (savedActiveId.isNotBlank() && savedActiveId in byId) {
                _activeThreadId.value = savedActiveId
            }
            recomputeHiddenIdsLocked()
        }
    }

    private fun loadMessagesLocked(threadId: String): List<TeamDotThreadItem> {
        return parseMessagesJson((journal.cached(threadFile(threadId)) as? JSONArray)?.toString())
    }

    internal fun parseMessagesJson(raw: String?): List<TeamDotThreadItem> {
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
                                    runCatching { com.agclio.domain.model.AgentKind.valueOf(it) }.getOrNull()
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
                                            videoAsset = a.optJSONObject("videoAsset")?.toDotVideoAssetRef(),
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
                            senderMembershipId = obj.optString("senderMembershipId").takeIf { it.isNotBlank() },
                            senderAgent = obj.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                                runCatching { com.agclio.domain.model.AgentKind.valueOf(it) }.getOrNull()
                            },
                            senderName = obj.optString("senderName").takeIf { it.isNotBlank() },
                            groupStatus = settledStatus,
                            errorReason = dotVisibleReply(obj.optString("errorReason")).takeIf { it.isNotBlank() },
                            failed = failed || settledStatus == GroupBubbleStatus.FAILED,
                            executionTools = decodeDotExecutionTools(obj.optJSONArray("executionTools")),
                            soloContextReceipt = obj.optString("soloContextReceipt").takeIf { it.isNotBlank() },
                            replyTo = obj.optJSONObject("replyTo")?.let { r ->
                                val refId = r.optString("messageId", "").ifBlank { return@let null }
                                val refSnippet = r.optString("snippet", "").ifBlank { return@let null }
                                TeamDotReplyRef(
                                    messageId = refId,
                                    senderName = r.optString("senderName", "").ifBlank { "Dot" },
                                    snippet = refSnippet,
                                    groupMemberId = r.optString("groupMemberId").takeIf { it.isNotBlank() },
                                    senderAgent = r.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                                        runCatching { com.agclio.domain.model.AgentKind.valueOf(it) }.getOrNull()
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

    private fun saveMessagesLocked(threadId: String, items: List<TeamDotThreadItem>, intent: DotHistoryIntent) {
        dirtyThreadSnapshots[threadId] = items.takeLast(MAX_PERSISTED_MESSAGES)
        dirtyMessageIntents.getOrPut(threadId) { mutableListOf() }.add(intent)
        scheduleFlushLocked()
    }

    private fun indexSnapshotLocked(): IndexSnapshot {
        val threadsSnapshot = _threads.value
        val hidden = LinkedHashSet<String>(retiredHiddenIds)
        threadsSnapshot.forEach { hidden.addAll(it.boundBackendConversationIds) }
        return IndexSnapshot(_activeThreadId.value, threadsSnapshot, hidden)
    }

    private fun saveIndexLocked() {
        if (!indexDirty) dirtyIndexBase = lastIndexIntent
        lastIndexIntent = encodeIndex(indexSnapshotLocked())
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

    private suspend fun flushPendingWrites() {
        while (true) {
            val threadBatch: List<Triple<String, List<TeamDotThreadItem>, List<DotHistoryIntent>>>
            val indexIntent: JSONObject?
            synchronized(lock) {
                if (dirtyThreadSnapshots.isEmpty() && !indexDirty) {
                    persistScheduled = false
                    return
                }
                threadBatch = dirtyThreadSnapshots.entries.map { (id, items) ->
                    Triple(id, items, dirtyMessageIntents.remove(id).orEmpty())
                }
                dirtyThreadSnapshots.clear()
                indexIntent = if (indexDirty) {
                    indexDirty = false
                    JSONObject().put("kind", "index").put("value", lastIndexIntent)
                        .put("previous", dirtyIndexBase ?: JSONObject.NULL).also { dirtyIndexBase = null }
                } else null
            }
            // Persist every local intent before either network reconciliation or resource ownership I/O.
            val unwritten = threadBatch.toMutableList()
            var pendingIndex = indexIntent
            try {
                while (unwritten.isNotEmpty()) {
                    val (threadId, _, intents) = unwritten.first()
                    intents.filterIsInstance<DotHistoryIntent.EnqueueGroup>().forEach { persistGroupWavePayload(appContext, it) }
                    journal.stage(threadFile(threadId), false, intents.map(DotHistoryIntent::json))
                    unwritten.removeAt(0)
                    requestHistorySync(threadId)
                }
                pendingIndex?.let {
                    journal.stage(indexFile, true, listOf(it))
                    requestHistorySync(null)
                }
                pendingIndex = null
            } catch (failure: Exception) {
                // Retain failed disk writes ahead of any newer UI intents; don't busy-loop.
                synchronized(lock) {
                    for ((id, items, intents) in unwritten) {
                        dirtyThreadSnapshots.putIfAbsent(id, items)
                        val later = dirtyMessageIntents.remove(id).orEmpty()
                        dirtyMessageIntents[id] = (intents + later).toMutableList()
                    }
                    pendingIndex?.let {
                        dirtyIndexBase = it.optJSONObject("previous")
                        indexDirty = true
                    }
                    persistScheduled = false
                }
                android.util.Log.e("AgclioDotHistory", "Could not persist Dot history; intent retained", failure)
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                return
            }
        }
    }

    private suspend fun updateMessageResources(threadId: String, items: List<TeamDotThreadItem>) {
        runCatching {
            val files = com.agclio.data.files.AttachedFiles
            val newAttachments = items.takeLast(MAX_PERSISTED_MESSAGES).filterIsInstance<TeamDotThreadItem.UserBubble>()
                .flatMap { it.attachments }.filter { it.videoAsset == null }.map { a -> com.agclio.domain.model.ChatAttachment(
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
            if (staged && txn != null) runCatching {
                files.replaceCopies(appContext, owner, txn, newAttachments)
                lastIndexedAttachments[threadId] = newAttachments
                lastResourceAttempt.remove(threadId)
            }.onFailure { android.util.Log.e("AgclioResources", "Could not commit Dot resources", it) }
        }
    }

    private fun encodeIndex(snap: IndexSnapshot): JSONObject {
            val arr = JSONArray()
            snap.threads.forEach { meta ->
                val obj = JSONObject().apply {
                    put("id", meta.id)
                    put("title", meta.title)
                    put("createdAtMs", meta.createdAtMs)
                    put("updatedAtMs", meta.updatedAtMs)
                    put("lastPreview", meta.lastPreview)
                    put("mode", meta.mode.name)
                    if (meta.presetId.isNotBlank()) put("presetId", meta.presetId)
                    if (meta.avatarEmoji.isNotBlank()) put("avatarEmoji", meta.avatarEmoji)
                    put("boundBackendConversationIds", JSONArray(meta.boundBackendConversationIds.toList()))
                    put("boundTeamRootIds",JSONArray(meta.boundTeamRootIds.toList()))
                }
                arr.put(obj)
            }
            return JSONObject().apply {
                put("activeThreadId", snap.activeThreadId)
                put("threads", arr)
                put("hiddenBackendConversationIds", JSONArray(snap.hiddenIds.toList()))
            }
    }

    companion object {
        private const val DEFAULT_THREAD_TITLE = "Dot"
        internal const val SOLO_STREAM_ID = "dot-stream-solo"
        internal const val GROUP_STREAM_ID = "dot-stream-group"
        internal const val VIDEO_ROOM_ID = "dot-room-video"
        internal const val NOVEL_ROOM_ID = "dot-room-novel"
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
