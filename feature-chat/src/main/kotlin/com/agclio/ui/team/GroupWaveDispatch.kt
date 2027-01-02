package com.agclio.ui.team

import android.content.Context
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.localTeamHosts
import com.agclio.domain.model.ChatAttachment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.File
import android.util.AtomicFile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private fun wavePayloadFile(context: Context, id: String): File =
    File(File(context.filesDir, "team_dot/group_wave_payloads"), "${UUID.nameUUIDFromBytes(id.toByteArray(Charsets.UTF_8))}.json")

internal fun readGroupWavePayload(context: Context, id: String): JSONObject? = runCatching {
    JSONObject(AtomicFile(wavePayloadFile(context, id)).readFully().toString(Charsets.UTF_8))
}.getOrNull()

internal fun deleteGroupWavePayload(context: Context, id: String) { AtomicFile(wavePayloadFile(context, id)).delete() }

internal fun persistGroupWavePayload(context: Context, intent: DotHistoryIntent.EnqueueGroup) {
    val file = wavePayloadFile(context, intent.item.id)
    file.parentFile?.mkdirs()
    val atomic = AtomicFile(file)
    val stream = atomic.startWrite()
    try {
        stream.write(intent.payload.encode(context).toString().toByteArray(Charsets.UTF_8))
        stream.fd.sync()
        atomic.finishWrite(stream)
    } catch (failure: Exception) { atomic.failWrite(stream); throw failure }
}

/** APP-owned immutable dispatch inputs; Rust owns queue ordering and native attempt state. */
internal data class GroupWavePayload(
    val user: TeamDotThreadItem.UserBubble,
    val config: TeamDotConfig,
    val attachments: List<ChatAttachment>,
    val nudgeMemberId: String? = null,
    val runtimeId: String,
    val profileId: String,
) {
    fun matchesHost(context: Context): Boolean = runtimeId == RuntimeEnvironments.current(context).id &&
        profileId == AgentPersistentStorage.activeProfile(context)

    fun encode(context: Context): JSONObject = JSONObject()
        .put("user", encodeDotDispatchItem(user))
        .put("config", TeamDotPreferences.get(context).encodeConfig(config))
        .put("attachments", Json.encodeToString(attachments))
        .put("resourceIds", JSONArray(attachments.map { it.rustResourceId ?: JSONObject.NULL }))
        .put("nudgeMemberId", nudgeMemberId ?: JSONObject.NULL)
        .put("runtimeId", runtimeId).put("profileId", profileId)

    companion object {
        fun decode(context: Context, store: TeamDotConversationStore, raw: JSONObject): GroupWavePayload? = runCatching {
            val user = store.parseMessagesJson(JSONArray().put(raw.getJSONObject("user")).toString())
                .single().let { (it as TeamDotThreadItem.UserBubble).copy(reactions = emptyList()) }
            val config = TeamDotPreferences.get(context).loadFromDisk(raw.getJSONObject("config"))
            val ids = raw.optJSONArray("resourceIds")
            val attachments = Json.decodeFromString<List<ChatAttachment>>(raw.getString("attachments"))
                .mapIndexed { index, attachment -> attachment.copy(rustResourceId =
                    ids?.takeUnless { it.isNull(index) }?.optString(index)?.takeIf(String::isNotBlank)) }
            GroupWavePayload(user, config, attachments, raw.optString("nudgeMemberId").takeUnless { it.isBlank() || it == "null" },
                raw.getString("runtimeId"), raw.getString("profileId"))
        }.getOrNull()
    }
}

internal class GroupWaveDispatcher(private val context: Context, private val store: TeamDotConversationStore) {
    private companion object {
        val worker = UUID.randomUUID().toString()
    }

    suspend fun claim(roomId: String): GroupDispatchClaim? {
        val id = UUID.randomUUID().toString()
        val host = RustPublicServices.localTeamHosts.value ?: return null
        val result = RustPublicServices.teamControlDotStore(context, JSONObject()
            .put("action", "group_dispatch").put("thread_id", roomId).put("operation", "claim_concurrent")
            .put("worker", worker).put("claim_id", id), host)
            ?.takeIf { it.optBoolean("ok", false) } ?: return null
        val bound = RustPublicServices.localTeamHosts.value ?: return null
        if (bound !== host) return null
        store.updateGroupPending(
            roomId,
            bound,
            result.optLong("queueRevision", -1L),
            result.optBoolean("pending"),
            parseGroupRoomPresence(result.optJSONObject("groupPresence")),
        )
        val unknown = result.optJSONArray("unknown")
        for (i in 0 until (unknown?.length() ?: 0)) {
            val id = unknown?.optString(i).orEmpty()
            val noticeId = "group-dispatch-unknown-$id"
            val items = store.messagesOfThread(roomId)
            if (items.any { it.id == id } && items.none { it.id == noticeId }) {
                store.upsertMessage(roomId, TeamDotThreadItem.SystemNotice(noticeId, System.currentTimeMillis(),
                    context.getString(com.agclio.core.resources.R.string.team_dot_group_dispatch_unknown)))
            }
        }
        val message = result.optString("messageId").takeIf(String::isNotBlank) ?: return null
        return GroupDispatchClaim(context, store, roomId, message, worker, id, bound)
    }
}

/** Scoped only to the single app worker's claimed message. Each member invocation has its own durable attempt. */
internal class GroupDispatchClaim(
    private val context: Context,
    private val store: TeamDotConversationStore,
    val roomId: String,
    val messageId: String,
    private val worker: String,
    private val claimId: String,
    private val host: RustLocalBridge.Session,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GroupDispatchClaim>
    @Volatile var failedBeforeDispatch: Boolean = false

    private suspend fun op(name: String, body: JSONObject = JSONObject()): JSONObject? {
        // A disconnected/replaced host cannot authorize another native send.
        if (RustPublicServices.localTeamHosts.value !== host) return null
        return RustPublicServices.teamControlDotStore(context, body.put("action", "group_dispatch")
            .put("thread_id", roomId).put("operation", name).put("worker", worker).put("claim_id", claimId), host)
            ?.takeIf { it.optBoolean("ok", false) && RustPublicServices.localTeamHosts.value === host }
            ?.also {
                store.updateGroupPending(
                    roomId,
                    host,
                    it.optLong("queueRevision", -1L),
                    it.optBoolean("pending"),
                    parseGroupRoomPresence(it.optJSONObject("groupPresence")),
                )
            }
    }

    suspend fun beginWave(request: JSONObject, pace: String): JSONObject? =
        op("begin_wave", JSONObject().put("request", request).put("pace", pace))?.optJSONObject("batch")

    suspend fun advanceWave(step: Int, replies: org.json.JSONArray): JSONObject? =
        op("advance_wave", JSONObject().put("step", step).put("replies", replies))

    suspend fun reserve(memberId: String): String? {
        val id = UUID.randomUUID().toString()
        return id.takeIf { op("reserve", JSONObject().put("attempt_id", id).put("member_id", memberId))
            ?.optBoolean("reserved") == true }
    }

    data class PeerReservations(val attempts: Map<String, String>, val deliveryKey: String)
    suspend fun reservePeer(sourceAttempt: String, bubble: TeamDotThreadItem.DotBubble, activeTargets: Set<String>): PeerReservations? {
        val response = op("reserve_peer", JSONObject().put("source_attempt_id", sourceAttempt)
            .put("message", encodeDotDispatchItem(bubble.copy(executionTools = emptyList())))
            .put("active_targets", org.json.JSONArray(activeTargets.toList()))) ?: return null
        val attempts = response.optJSONObject("peerAttempts") ?: return null
        val targets = attempts.keys().asSequence().mapNotNull { member ->
            attempts.optString(member).takeIf(String::isNotBlank)?.let { member to it }
        }.toMap()
        return PeerReservations(targets, response.optString("deliveryKey", ""))
    }

    fun nativeDispatch(attemptId: String, memberId: String) =
        com.agclio.data.session.GroupNativeDispatch(roomId, messageId, worker, claimId, attemptId, memberId)

    suspend fun settleResult(attemptId: String, state: String, sessionId: String?): JSONObject? =
        op("settle", JSONObject().put("attempt_id", attemptId).put("state", state).put("session_id", sessionId.orEmpty()))

    suspend fun settle(attemptId: String, state: String, sessionId: String?): String? =
        settleResult(attemptId, state, sessionId)?.optString("attemptState")?.takeIf { it.isNotBlank() && it != "null" }

    suspend fun settleReply(attemptId: String, sessionId: String?, input: JSONObject): JSONObject? =
        op("settle", JSONObject().put("attempt_id", attemptId).put("state", "completed")
            .put("session_id", sessionId.orEmpty()).put("final_reply", input))

    suspend fun updatePresence(
        memberId: String,
        reading: Boolean? = null,
        receipt: GroupReadStatus? = null,
        clearReceipt: Boolean = false,
    ): Boolean {
        val body = JSONObject().put("member_id", memberId)
        if (reading != null) body.put("reading", reading)
        if (receipt != null) body.put("receipt", receipt.name)
        if (clearReceipt) body.put("clear_receipt", true)
        return op("update_presence", body) != null
    }

    suspend fun finish(success: Boolean, abandoned: Boolean) {
        val result = op("finish", JSONObject().put("successful", success).put("abandoned", abandoned))
        if (result?.optBoolean("finished") == true) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.removeGroupWavePayload(messageId)
        }
    }
}

/** Match the at-most-40 native receipt IDs against the visible timeline in one pass. */
internal fun visibleGroupReceipts(
    receipts: Map<String, Map<String, GroupReadStatus>>,
    timeline: List<TeamDotThreadItem>,
): Map<String, Map<String, GroupReadStatus>> {
    if (receipts.isEmpty() || timeline.isEmpty()) return emptyMap()
    val visible = HashSet<String>(receipts.size)
    for (index in timeline.indices.reversed()) {
        val id = timeline[index].id
        if (id in receipts) {
            visible.add(id)
            if (visible.size == receipts.size) return receipts
        }
    }
    return receipts.filterKeys { it in visible }
}

/** Rust-authoritative per-room online presence & read-receipt projection. */
internal data class GroupRoomPresence(
    val running: Boolean = false,
    val readingMemberIds: Set<String> = emptySet(),
    val receipts: Map<String, Map<String, GroupReadStatus>> = emptyMap(),
)

/** The host drain indicates its actual room; the Rust projection owns online presence. */
internal inline fun GroupRoomPresence.isRunningFor(
    roomId: String,
    runningRoom: String?,
    locallyPaused: () -> Boolean,
): Boolean = runningRoom == roomId || (running && !locallyPaused())

/** Rust Settle already drops reading for a terminal attempt and preserves its
 * receipt. Never restore a historical receipt after an unobserved invocation. */
internal inline fun publishInterruptedGroupPresence(
    receiptSettled: Boolean,
    nativeReceiptSettled: Boolean,
    observedReply: Boolean,
    publish: (GroupReadStatus?) -> Unit,
) {
    if (receiptSettled || (nativeReceiptSettled && !observedReply)) return
    // null is an omitted receipt field, not a command to clear the existing one.
    publish(if (observedReply) GroupReadStatus.READ else null)
}

internal fun parseGroupRoomPresence(raw: JSONObject?): GroupRoomPresence? {
    if (raw == null) return null
    val running = raw.optBoolean("running", false)
    val readingArray = raw.optJSONArray("readingMemberIds")
    val readingIds = LinkedHashSet<String>()
    for (i in 0 until (readingArray?.length() ?: 0)) {
        readingArray?.optString(i)?.takeIf(String::isNotBlank)?.let(readingIds::add)
    }
    val receiptsObj = raw.optJSONObject("receipts")
    val receipts = LinkedHashMap<String, Map<String, GroupReadStatus>>()
    if (receiptsObj != null) {
        val msgKeys = receiptsObj.keys()
        while (msgKeys.hasNext()) {
            val msgId = msgKeys.next()
            val memberObj = receiptsObj.optJSONObject(msgId) ?: continue
            val perMsg = LinkedHashMap<String, GroupReadStatus>()
            val memberKeys = memberObj.keys()
            while (memberKeys.hasNext()) {
                val memberId = memberKeys.next()
                val statusName = memberObj.optString(memberId)
                val status = GroupReadStatus.entries.firstOrNull { it.name == statusName }
                if (status != null) perMsg[memberId] = status
            }
            if (perMsg.isNotEmpty()) receipts[msgId] = perMsg
        }
    }
    return GroupRoomPresence(running = running, readingMemberIds = readingIds, receipts = receipts)
}

/** The APP only retains the newest host-scoped Rust queue projection and acknowledged local intent. */
internal class GroupQueueProjection(
    private val currentHost: () -> Any? = { RustPublicServices.localTeamHosts.value },
) {
    private val lock = Any()
    private var projectionHost: Any? = null
    private val _groupQueueUpdates = MutableStateFlow<Map<String, Long>>(emptyMap())
    val groupQueueUpdates = _groupQueueUpdates.asStateFlow()
    private val _roomPresence = MutableStateFlow<Map<String, GroupRoomPresence>>(emptyMap())
    val roomPresence = _roomPresence.asStateFlow()
    private data class QueueProjection(val revision: Long, val pending: Boolean)
    private val groupPending = mutableMapOf<String, QueueProjection>()
    private val groupSyncedRooms = mutableSetOf<String>()
    // This is an acknowledged APP journal intent, not the online host projection.
    // GroupChatRouter checks this while holding its local dispatch lock.
    // Keep that independent receipt read lock-free to avoid a lock inversion
    // with StateFlow presence publication and the UI's running-room check.
    private val groupCommittedMessage = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun refreshHostLocked(): Any? {
        val host = currentHost()
        if (projectionHost !== host) {
            projectionHost = host
            groupPending.clear()
            groupSyncedRooms.clear()
            _roomPresence.value = emptyMap()
        }
        return host
    }

    // Called by the existing host connection observer. Read the current host,
    // not a possibly delayed collector emission.
    fun hostChanged() = synchronized(lock) { refreshHostLocked(); Unit }

    fun syncedWith(roomId: String, host: Any) = synchronized(lock) {
        projectionHost === host && currentHost() === host && roomId in groupSyncedRooms
    }

    fun committedMessage(roomId: String): String? = groupCommittedMessage[roomId]

    fun presenceOf(roomId: String): GroupRoomPresence = synchronized(lock) {
        if (projectionHost !== currentHost()) GroupRoomPresence()
        else _roomPresence.value[roomId] ?: GroupRoomPresence()
    }

    fun hasPending(roomId: String): Boolean = synchronized(lock) {
        projectionHost === currentHost() && groupPending[roomId]?.pending == true
    }

    fun updatePending(
        roomId: String,
        host: Any,
        revision: Long,
        pending: Boolean,
        presence: GroupRoomPresence? = null,
    ): Boolean = synchronized(lock) {
        if (refreshHostLocked() !== host || revision < 0) return@synchronized false
        val prior = groupPending[roomId]
        if (prior != null && prior.revision > revision) return@synchronized false
        val changed = prior == null || prior.revision < revision
        if (changed) groupPending[roomId] = QueueProjection(revision, pending)
        // The revision check and its presence publication must be one operation;
        // a concurrent older native receipt must never overwrite a newer one.
        if (presence != null && _roomPresence.value[roomId] != presence) {
            _roomPresence.value = _roomPresence.value + (roomId to presence)
        }
        changed
    }

    fun acknowledged(threadId: String, host: Any, pending: Boolean, latestEnqueue: String?) {
        latestEnqueue?.let { groupCommittedMessage[threadId] = it }
        // Journal acknowledgement may have completed just before a disconnect.
        // Preserve it, but never let an old host mark a new host's room as synced.
        val wake = synchronized(lock) {
            if (refreshHostLocked() !== host) false
            else groupSyncedRooms.add(threadId) || pending || latestEnqueue != null
        }
        // This is only a wakeup, not state; emit outside the projection lock.
        // The receiver checks the current host and the authoritative pending bit.
        if (wake) _groupQueueUpdates.update { it + (threadId to ((it[threadId] ?: 0L) + 1L)) }
    }
}
