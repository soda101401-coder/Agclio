package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

// TeamControlWire.kt owns the wire DTOs; this file owns one transport and live channel.
class TeamControlClient(
    private val appContext: Context,
    private val activeHostProvider: () -> RustLocalBridge.Session? = { RustPublicServices.localTeamHosts.value },
) {
    private fun resolveHost(expectedHost: RustLocalBridge.Session? = null): RustLocalBridge.Session? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        val host = expectedHost ?: activeHostProvider() ?: return null
        return host.takeIf { it.isAlive && CAPABILITY_TEAM_CONTROL in it.capabilities }
    }

    fun isActive(expectedHost: RustLocalBridge.Session? = null): Boolean = resolveHost(expectedHost) != null

    suspend fun health(
        expectedHost: RustLocalBridge.Session? = null,
        previous: TeamControlHealthState? = null,
    ): TeamControlHealthState? {
        val host = resolveHost(expectedHost) ?: return null
        val raw = RustPublicServices.teamControlHealth(appContext, host) ?: return null
        return TeamControlHealthState.fromJson(raw, previous)
    }

    suspend fun snapshot(
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlSnapshot? {
        val host = resolveHost(expectedHost) ?: return null
        val raw = RustPublicServices.teamControlSnapshot(appContext, rootSessionId, host) ?: return null
        if (!raw.optBoolean("ok", true)) return null
        return TeamControlSnapshot.fromJson(raw)
    }

    suspend fun eventsSince(
        epoch: String?,
        sinceSeq: Long?,
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlEventsReplay? {
        val host = resolveHost(expectedHost) ?: return null
        val raw = RustPublicServices.teamControlEventsSince(appContext, epoch, sinceSeq, rootSessionId, host)
            ?: return null
        if (!raw.optBoolean("ok", true)) return null
        val respEpoch = raw.optString("epoch")
        val respSeq = raw.optLong("seq", 0L)
        return when (raw.optString("status")) {
            "current" -> TeamControlEventsReplay.Current(respEpoch, respSeq)
            "replay" -> {
                val events = raw.optJSONArray("events").teamControlObjectsNotNull(TeamControlEvent::fromJson)
                TeamControlEventsReplay.Replay(respEpoch, respSeq, events)
            }
            else -> TeamControlEventsReplay.ResyncRequired(
                epoch = respEpoch,
                seq = respSeq,
                reason = raw.optString("reason", "unknown"),
            )
        }
    }

    suspend fun admission(body:JSONObject,expectedHost:RustLocalBridge.Session?=null):JSONObject? {
        val host=resolveHost(expectedHost) ?: return null
        return RustPublicServices.teamControlAdmission(appContext,body,host)?.takeIf { it.optBoolean("ok",false) }
    }

    suspend fun dotStore(body: JSONObject, expectedHost: RustLocalBridge.Session? = null): JSONObject? {
        val host = resolveHost(expectedHost) ?: return null
        return RustPublicServices.teamControlDotStore(appContext, body, host)?.takeIf { it.optBoolean("ok", false) }
    }

    suspend fun subagentSchedule(body: JSONObject, expectedHost: RustLocalBridge.Session? = null): JSONObject? {
        val host = resolveHost(expectedHost) ?: return null
        return RustPublicServices.teamControlSubagentSchedule(appContext, body, host)?.takeIf { it.optBoolean("ok", false) }
    }

    suspend fun updateNodePhase(
        sessionId: String,
        status: TeamControlNodeStatus,
        summary: String? = null,
        triggeredBy: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlNode? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "phase")
            .put("session_id", sessionId)
            .put("status", status.name)
        if (summary != null) body.put("summary", summary)
        if (!triggeredBy.isNullOrBlank()) body.put("triggered_by", triggeredBy)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun turnFinished(
        sessionId: String,
        status: TeamControlNodeStatus,
        summary: String,
        immediateWake: Boolean = false,
        suppressWakeup: Boolean = false,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlNode? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "turn_finished")
            .put("session_id", sessionId)
            .put("status", status.name)
            .put("summary", summary)
            .put("immediate_wake", immediateWake)
            .put("suppress_wakeup", suppressWakeup)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun dismissNode(
        sessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = resolveHost(expectedHost) ?: return false
        val body = JSONObject()
            .put("action", "dismiss")
            .put("session_id", sessionId)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return false
        return raw.optBoolean("ok", false)
    }

    suspend fun closeRoot(
        rootSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Int {
        val host = resolveHost(expectedHost) ?: return 0
        val body = JSONObject()
            .put("action", "close_root")
            .put("root_session_id", rootSessionId)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return 0
        return raw.optInt("closed_nodes", 0)
    }

    suspend fun claimNextMailboxMessage(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlMailboxMessage? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "claim")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return null
        val msgObj = raw.optJSONObject("message") ?: return null
        val parsed = TeamControlMailboxMessage.fromJson(msgObj)
        return parsed.takeIf { it.messageId.isNotBlank() && it.recipientSessionId.isNotBlank() }
    }

    suspend fun ackMailboxMessage(
        messageId: String,
        delivered: Boolean,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = resolveHost(expectedHost) ?: return false
        val body = JSONObject()
            .put("action", "ack")
            .put("message_id", messageId)
            .put("delivered", delivered)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return false
        return raw.optBoolean("ok", false)
    }

    suspend fun holdMailbox(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Int {
        val host = resolveHost(expectedHost) ?: return 0
        val body = JSONObject()
            .put("action", "hold")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return 0
        return raw.optInt("held_count", 0)
    }

    suspend fun resumeMailbox(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Int {
        val host = resolveHost(expectedHost) ?: return 0
        val body = JSONObject()
            .put("action", "resume")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return 0
        return raw.optInt("resumed_count", 0)
    }

    suspend fun flushWakeups(
        forceAll: Boolean = false,
        expectedHost: RustLocalBridge.Session? = null,
    ): List<TeamControlMailboxMessage> {
        val host = resolveHost(expectedHost) ?: return emptyList()
        val body = JSONObject()
            .put("action", "flush_wakeups")
            .put("force_all", forceAll)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return emptyList()
        return raw.optJSONArray("flushed").teamControlObjects(TeamControlMailboxMessage::fromJson)
    }

    suspend fun upsertTask(
        taskId: String,
        rootSessionId: String,
        title: String,
        description: String = "",
        status: TeamControlTaskStatus = TeamControlTaskStatus.PENDING,
        priority: Int = 0,
        assignedSessionId: String? = null,
        dependsOn: List<String> = emptyList(),
        parentTaskId: String? = null,
        handoffContext: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlTask? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "upsert")
            .put("task_id", taskId)
            .put("root_session_id", rootSessionId)
            .put("title", title)
            .put("description", description)
            .put("status", status.name)
            .put("priority", priority)
            .put("depends_on", JSONArray(dependsOn))
        if (!assignedSessionId.isNullOrBlank()) body.put("assigned_session_id", assignedSessionId)
        if (!parentTaskId.isNullOrBlank()) body.put("parent_task_id", parentTaskId)
        if (!handoffContext.isNullOrBlank()) body.put("handoff_context", handoffContext)
        val raw = RustPublicServices.teamControlTasks(appContext, body, host) ?: return null
        return raw.optJSONObject("task")?.let(TeamControlTask::fromJson)
    }

    companion object {
        const val CAPABILITY_TEAM_CONTROL = "team-control-v1"
    }
}

/**
 * Single process-wide live channel for `team-control-v1`.
 *
 * Maintains ONE WebSocket connection, ONE monotonic `{epoch, seq}` cursor, and ONE authoritative
 * snapshot/health state shared across `NativeTeamRuntime`, `TeamDotController`, and `ChatLocalTeamMode`.
 * Subscribes to WS events first, loads `/snapshot` + `/health`, drains buffered post-snapshot events,
 * and falls back to `/events` replay or full `/snapshot` resync on any `{epoch, seq}` gap.
 */
class TeamControlChannel private constructor(appContext: Context) {
    val client = TeamControlClient(appContext.applicationContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private var lastEventEpoch: String = ""
    private var lastEventSeq: Long = 0L

    private val _snapshot = MutableStateFlow(TeamControlSnapshot())
    val snapshot: StateFlow<TeamControlSnapshot> = _snapshot.asStateFlow()

    // Publish the authenticated host and its fresh graph atomically to UI consumers.
    private val _liveSnapshot = MutableStateFlow<OwnedTeamControlSnapshot?>(null)
    val liveSnapshot: StateFlow<OwnedTeamControlSnapshot?> = _liveSnapshot.asStateFlow()

    private fun publishLiveSnapshot(host: RustLocalBridge.Session, snap: TeamControlSnapshot) {
        if (RustPublicServices.localTeamHosts.value === host && client.isActive(host)) {
            val previous = _liveSnapshot.value
            if (previous != null && previous.host === host && previous.snapshot.epoch == snap.epoch && previous.snapshot.seq > snap.seq) return
            _liveSnapshot.value = OwnedTeamControlSnapshot(host, snap)
        }
    }

    private val _health = MutableStateFlow<TeamControlHealthState?>(null)
    val health: StateFlow<TeamControlHealthState?> = _health.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _events = MutableSharedFlow<TeamControlEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<TeamControlEvent> = _events.asSharedFlow()

    private val _resyncEvents = MutableSharedFlow<TeamControlSnapshot>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val resyncEvents: SharedFlow<TeamControlSnapshot> = _resyncEvents.asSharedFlow()

    private fun resetStateLocked() {
        _liveSnapshot.value = null
        _connected.value = false
        _health.value = null
        _snapshot.value = TeamControlSnapshot()
        lastEventEpoch = ""
        lastEventSeq = 0L
    }

    init {
        scope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                syncMutex.withLock { resetStateLocked() }
                if (host == null || AuthPreferences.isRemoteEndpoint() ||
                    TeamControlClient.CAPABILITY_TEAM_CONTROL !in host.capabilities
                ) {
                    return@collectLatest
                }
                var reconnectAttempt = 0
                while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                    val buffered = ArrayDeque<TeamControlEvent>()
                    var snapshotReady = false
                    try {
                        RustPublicServices.localTeamControlEvents(host).collect { raw ->
                            val type = raw.optString("type")
                            if (type == "connected") {
                                var resyncedSnap: TeamControlSnapshot? = null
                                val drainedEvents = mutableListOf<TeamControlEvent>()
                                syncMutex.withLock {
                                    val snap = client.snapshot(expectedHost = host)
                                    if (snap != null) {
                                        if (_snapshot.value != snap) _snapshot.value = snap
                                        lastEventEpoch = snap.epoch
                                        lastEventSeq = snap.seq
                                        snapshotReady = true
                                        reconnectAttempt = 0
                                        _connected.value = true
                                        publishLiveSnapshot(host, snap)
                                        resyncedSnap = snap
                                        while (buffered.isNotEmpty()) {
                                            val queued = buffered.removeFirst()
                                            if (queued.epoch == lastEventEpoch && queued.seq > lastEventSeq) {
                                                drainedEvents += handleEventLocked(queued, host)
                                            }
                                        }
                                    } else {
                                        _connected.value = false
                                    }
                                    client.health(expectedHost = host, previous = _health.value)?.let {
                                        if (_health.value != it) _health.value = it
                                    }
                                }
                                if (RustPublicServices.localTeamHosts.value !== host) return@collect
                                resyncedSnap?.let { _resyncEvents.tryEmit(it) }
                                drainedEvents.forEach { ev ->
                                    if (!_events.tryEmit(ev)) {
                                        _resyncEvents.tryEmit(_snapshot.value)
                                    }
                                }
                            } else if (type == "team_control_event") {
                                val event = TeamControlEvent.fromJson(raw) ?: return@collect
                                val emitted = mutableListOf<TeamControlEvent>()
                                var resyncedSnap: TeamControlSnapshot? = null
                                syncMutex.withLock {
                                    if (!snapshotReady) {
                                        buffered.addLast(event)
                                        if (buffered.size > 256) buffered.removeFirst()
                                    } else {
                                        val prevEpoch = lastEventEpoch
                                        val prevSeq = lastEventSeq
                                        emitted += handleEventLocked(event, host)
                                        if (lastEventEpoch != prevEpoch || lastEventSeq > prevSeq + 1L) {
                                            resyncedSnap = _snapshot.value
                                        }
                                    }
                                }
                                if (RustPublicServices.localTeamHosts.value !== host) return@collect
                                resyncedSnap?.let { _resyncEvents.tryEmit(it) }
                                emitted.forEach { ev ->
                                    if (!_events.tryEmit(ev)) {
                                        _resyncEvents.tryEmit(_snapshot.value)
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Reconnect on transient drop; finally clears _connected below.
                    } finally {
                        _liveSnapshot.value = null
                        _connected.value = false
                    }
                    val ceilingMs = (500L shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(15_000L)
                    reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(10)
                    delay(kotlin.random.Random.nextLong(100L, ceilingMs + 1L))
                }
                syncMutex.withLock { resetStateLocked() }
            }
        }
    }

    suspend fun refreshNow() {
        syncMutex.withLock {
            if (!client.isActive()) {
                resetStateLocked()
                return
            }
            val host = RustPublicServices.localTeamHosts.value ?: return
            client.snapshot(expectedHost = host)?.takeIf { RustPublicServices.localTeamHosts.value === host }?.let { snap ->
                _snapshot.value = snap
                // An HTTP refresh cannot by itself make a disconnected event stream live.
                if (_liveSnapshot.value?.host === host) publishLiveSnapshot(host, snap)
                // HTTP snapshots can already include events still queued on the WS.
                // Keep the event cursor independent so event consumers see each native receipt.
            }
            client.health(expectedHost = host, previous = _health.value)
                ?.takeIf { RustPublicServices.localTeamHosts.value === host }?.let { _health.value = it }
        }
    }

    suspend fun refreshHealth() {
        syncMutex.withLock {
            if (!client.isActive()) {
                _health.value = null
                return
            }
            val updated = client.health(previous = _health.value)
            if (client.isActive() && updated != null) {
                _health.value = updated
            } else if (!client.isActive()) {
                _health.value = null
            }
        }
    }

    private suspend fun handleEventLocked(
        event: TeamControlEvent,
        host: RustLocalBridge.Session,
    ): List<TeamControlEvent> {
        if (event.epoch == lastEventEpoch && event.seq <= lastEventSeq) {
            return emptyList()
        }
        val isContiguous = event.epoch == lastEventEpoch && event.seq == lastEventSeq + 1L
        if (!isContiguous) {
            val replay = client.eventsSince(lastEventEpoch.ifBlank { null }, lastEventSeq, expectedHost = host)
            when (replay) {
                is TeamControlEventsReplay.Replay -> {
                    if (replay.events.isNotEmpty()) {
                        lastEventEpoch = replay.epoch.ifBlank { event.epoch }
                        lastEventSeq = replay.events.maxOf { it.seq }.coerceAtLeast(replay.seq)
                        refreshEventProjectionLocked(host, lastEventEpoch, lastEventSeq)
                        return replay.events
                    }
                }
                is TeamControlEventsReplay.Current -> {
                    lastEventEpoch = replay.epoch.ifBlank { lastEventEpoch }
                    lastEventSeq = replay.seq.coerceAtLeast(lastEventSeq)
                    refreshEventProjectionLocked(host, lastEventEpoch, lastEventSeq)
                    return emptyList()
                }
                is TeamControlEventsReplay.ResyncRequired, null -> {
                    val snap = client.snapshot(expectedHost = host)
                    if (RustPublicServices.localTeamHosts.value !== host) return emptyList()
                    if (snap != null) {
                        _snapshot.value = snap
                        publishLiveSnapshot(host, snap)
                        lastEventEpoch = snap.epoch
                        lastEventSeq = snap.seq
                    } else {
                        _liveSnapshot.value = null
                        lastEventEpoch = event.epoch
                        lastEventSeq = event.seq
                    }
                    refreshEventHealthLocked(host, lastEventEpoch, lastEventSeq)
                    return listOf(event)
                }
            }
        }
        // Contiguous event: advance event cursor strictly by this event's seq (not by a potentially newer
        // HTTP /snapshot seq) so in-flight WS events (e.g. wakeup_batch_flushed) are never dropped.
        lastEventEpoch = event.epoch
        lastEventSeq = event.seq
        refreshEventProjectionLocked(host, event.epoch, event.seq)
        return listOf(event)
    }

    /**
     * A real HTTP sample often already contains later WS events. Reuse it for
     * those events, but still emit each event in order (notably wakeups).
     * No debounce delay and no polling: the first uncovered event reads now.
     */
    private suspend fun refreshEventProjectionLocked(host: RustLocalBridge.Session, epoch: String, seq: Long) {
        val owned = _liveSnapshot.value
        if (owned?.host === host && owned.snapshot.coversTeamEvent(epoch, seq)) return
        val refreshed = client.snapshot(expectedHost = host)
        if (RustPublicServices.localTeamHosts.value !== host) return
        if (refreshed != null && refreshed.coversTeamEvent(epoch, seq)) {
            _snapshot.value = refreshed
            publishLiveSnapshot(host, refreshed)
        } else {
            // Retain the actual cached graph, not a fabricated newer sequence.
            _liveSnapshot.value = null
        }
        refreshEventHealthLocked(host, epoch, seq)
    }

    private suspend fun refreshEventHealthLocked(host: RustLocalBridge.Session, epoch: String, seq: Long) {
        if (_health.value?.coversTeamEvent(epoch, seq) == true) return
        client.health(expectedHost = host, previous = _health.value)
            ?.takeIf { RustPublicServices.localTeamHosts.value === host }?.let { _health.value = it }
    }

    companion object {
        @Volatile
        private var instance: TeamControlChannel? = null

        fun get(context: Context): TeamControlChannel =
            instance ?: synchronized(this) {
                instance ?: TeamControlChannel(context.applicationContext).also { instance = it }
            }
    }
}


internal fun TeamControlSnapshot.coversTeamEvent(epoch: String, seq: Long): Boolean =
    this.epoch == epoch && this.seq >= seq

internal fun TeamControlHealthState.coversTeamEvent(epoch: String, seq: Long): Boolean =
    !busy && this.epoch == epoch && this.seq >= seq
