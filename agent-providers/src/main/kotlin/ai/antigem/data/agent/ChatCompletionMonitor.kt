package ai.antigem.data.agent

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/**
 * Notices when a chat stops working: it was shown as running in the sidebar or active run state and no longer is
 * (for a short settle time, so a flicker between steps does not count). Gives a subtle vibration, publishes completion
 * events, and exposes [liveRunStates] so notifications and Android Live Updates share a single consistent source of truth.
 */
object ChatCompletionMonitor {
    // one thread: the monitor's state is only touched from here
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var started = false
    private var prefs: android.content.SharedPreferences? = null
    private lateinit var app: Application

    private val _vibrate = MutableStateFlow(true)
    /** A light buzz once when a chat finishes. */
    val vibrate: StateFlow<Boolean> = _vibrate.asStateFlow()

    private val _events = MutableSharedFlow<Conversation>(extraBufferCapacity = 8)
    /** A chat that has just finished working. */
    val events: SharedFlow<Conversation> = _events.asSharedFlow()

    private val _liveRunStates = MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap())
    /** Unified live run snapshots combining backend [AgentRuntimeObservation.activeRunStates] and conversation running flags. */
    val liveRunStates: StateFlow<Map<String, AgentRunSnapshot>> = _liveRunStates.asStateFlow()

    fun setVibrate(on: Boolean) {
        _vibrate.value = on
        prefs?.edit()?.putBoolean("vibrate_on_complete", on)?.apply()
    }

    @Synchronized
    fun start(application: Application, source: AgentRuntimeObservation) {
        if (started) return
        started = true
        app = application
        prefs = application.getSharedPreferences("chat_alerts", Context.MODE_PRIVATE)
        _vibrate.value = prefs?.getBoolean("vibrate_on_complete", true) ?: true
        AgentLiveUpdateNotification.initialize(application)
        scope.launch { loop(source) }
    }

    /**
     * How long a chat must stay idle before it counts as finished. Claude's running flag is the turn itself (it only
     * clears at the turn's result), so a short wait is enough; Antigravity's can blink off between steps.
     */
    private fun settleMs(c: Conversation): Long = if (c.agent != AgentKind.AGY) 300L else 1200L

    private suspend fun loop(source: AgentRuntimeObservation) {
        // all on one thread (see [scope]), so the maps need no locking
        val busyState = HashMap<String, Boolean>()
        val pending = HashMap<String, Job>()
        val lastActiveSnapshot = HashMap<String, AgentRunSnapshot>()
        val titleById = HashMap<String, String>()
        val modelById = HashMap<String, String>()

        fun activeSnapshotsForLiveUpdate(): List<AgentRunSnapshot> {
            val byId = LinkedHashMap<String, AgentRunSnapshot>()
            for ((id, snap) in _liveRunStates.value) {
                if (snap.isActive) byId[id] = snap
            }
            for ((id, isBusy) in busyState) {
                if (isBusy && id !in byId) {
                    lastActiveSnapshot[id]?.let { byId[id] = it }
                }
            }
            return byId.values.toList()
        }

        // reacts the moment the running state or activeRunStates changes, instead of polling
        combine(
            source.allConversations,
            source.systemConnectionState,
            source.activeRunStates
        ) { convs, conn, runStates ->
            Triple(convs, conn.isHubOnline, runStates)
        }.collect { (convs, hubOnline, runStates) ->
            val seen = HashSet<String>()
            val mergedStates = LinkedHashMap<String, AgentRunSnapshot>()

            for (c in convs) {
                seen += c.id
                if (c.title.isNotBlank()) titleById[c.id] = c.title
                if (c.modelId.isNotBlank()) modelById[c.id] = c.modelId.substringAfterLast('/')
                val snapshot = runStates[c.id]
                // the same signal the sidebar's running dot uses, unified with backend activeRunStates
                val convBusy = (c.isRunning && (hubOnline || c.agent != AgentKind.AGY)) ||
                    (c.agent == AgentKind.AGY && hubOnline && c.notFullyIdle)
                val busy = if (snapshot != null && snapshot.phase != AgentRunPhase.IDLE) snapshot.isActive else convBusy

                if (snapshot != null && (snapshot.isActive || snapshot.phase != AgentRunPhase.IDLE)) {
                    mergedStates[c.id] = snapshot
                } else if (convBusy) {
                    val phase = if (c.runPhase.isActive) c.runPhase else AgentRunPhase.GENERATING
                    mergedStates[c.id] = AgentRunSnapshot(
                        conversationId = c.id,
                        agent = c.agent,
                        phase = phase,
                        label = c.runSummary.orEmpty(),
                        updatedAtMs = c.updatedAt
                    )
                }

                when {
                    busy -> {
                        busyState[c.id] = true
                        mergedStates[c.id]?.takeIf { it.isActive }?.let { lastActiveSnapshot[c.id] = it }
                        pending.remove(c.id)?.cancel()
                    }
                    busyState[c.id] == true && pending[c.id] == null -> {
                        pending[c.id] = scope.launch {
                            delay(settleMs(c))
                            pending.remove(c.id)
                            busyState[c.id] = false
                            lastActiveSnapshot.remove(c.id)
                            onFinished(c)
                            val remaining = activeSnapshotsForLiveUpdate()
                            if (remaining.isEmpty()) {
                                val phase = snapshot?.phase?.takeIf { it.isTerminal }
                                    ?: if (c.runStatus.contains("FAIL", ignoreCase = true) || c.runStatus.contains("ERROR", ignoreCase = true)) {
                                        AgentRunPhase.FAILED
                                    } else {
                                        AgentRunPhase.COMPLETED
                                    }
                                AgentLiveUpdateNotification.showFinished(
                                    app = app,
                                    agent = c.agent,
                                    modelName = modelById[c.id],
                                    taskTitle = titleById[c.id],
                                    phase = phase
                                )
                            } else {
                                AgentLiveUpdateNotification.update(app, remaining, titleById.toMap(), modelById.toMap())
                            }
                        }
                    }
                    else -> busyState.putIfAbsent(c.id, false)
                }
            }

            // Preserve any active backend run snapshots not yet reflected in allConversations
            for ((id, snapshot) in runStates) {
                if (id !in mergedStates && snapshot.isActive) {
                    mergedStates[id] = snapshot
                    lastActiveSnapshot[id] = snapshot
                }
            }

            _liveRunStates.value = mergedStates
            pending.keys.filter { it !in seen }.forEach { pending.remove(it)?.cancel() }
            busyState.keys.retainAll(seen)
            lastActiveSnapshot.keys.retainAll { it in seen || mergedStates[it]?.isActive == true }
            titleById.keys.retainAll(seen)
            modelById.keys.retainAll(seen)
            val activeNow = activeSnapshotsForLiveUpdate()
            if (activeNow.isNotEmpty()) {
                AgentLiveUpdateNotification.update(app, activeNow, titleById.toMap(), modelById.toMap())
            }
        }
    }

    private fun onFinished(c: Conversation) {
        if (_vibrate.value) buzz()
        _events.tryEmit(c)
    }

    @Suppress("DEPRECATION")
    private fun buzz() {
        runCatching {
            val v = app.getSystemService(Vibrator::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(28, 60)) else v.vibrate(28)
        }
    }
}
