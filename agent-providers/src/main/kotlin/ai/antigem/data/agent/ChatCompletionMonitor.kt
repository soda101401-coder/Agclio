package ai.antigem.data.agent

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import ai.antigem.data.adb.ShizukuHyperIslandBypass
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Notices when a chat stops working: it was shown as running in the sidebar or active run state and no longer is
 * (for a short settle time, so a flicker between steps does not count). Gives a subtle vibration, publishes completion
 * events, and exposes [liveRunStates] so notifications and Android Live Updates share a single consistent source of truth
 * driven by the unified frontend chat state (works uniformly across Native, ACP, Paseo, and future agents).
 */
object ChatCompletionMonitor {
    // one thread: the monitor's state is only touched from here
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var started = false
    private var prefs: android.content.SharedPreferences? = null
    private lateinit var app: Application
    @Volatile
    private var observation: AgentRuntimeObservation? = null

    private val _vibrate = MutableStateFlow(true)
    /** A light buzz once when a chat finishes. */
    val vibrate: StateFlow<Boolean> = _vibrate.asStateFlow()

    private val _island = MutableStateFlow(true)
    val island: StateFlow<Boolean> = _island.asStateFlow()

    fun setIsland(enabled: Boolean) {
        prefs?.edit()?.putBoolean("task_island", enabled)?.apply()
        _island.value = enabled
    }

    private val _xiaomiCustomIsland = MutableStateFlow(false)
    /** Opt-in Xiaomi HyperOS custom focus island (`miui.focus.*`); off by default so standard Android native Live Update is used unless enabled. */
    val xiaomiCustomIsland: StateFlow<Boolean> = _xiaomiCustomIsland.asStateFlow()

    fun setXiaomiCustomIsland(enabled: Boolean) {
        prefs?.edit()?.putBoolean("xiaomi_custom_island", enabled)?.apply()
        _xiaomiCustomIsland.value = enabled
    }

    fun isXiaomiDevice(): Boolean =
        Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Redmi", ignoreCase = true)

    fun isXiaomiFocusAuthorized(context: Context): Boolean =
        AgentLiveUpdateLayout(context).focusPresentation(
            shizukuBypassAvailable = ShizukuHyperIslandBypass.isReady()
        ).allowed

    private val _events = MutableSharedFlow<Conversation>(extraBufferCapacity = 8)
    /** A chat that has just finished working. */
    val events: SharedFlow<Conversation> = _events.asSharedFlow()

    private val _liveRunStates = MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap())
    /** Unified live run snapshots combining frontend chat state, backend run states, and conversation running flags. */
    val liveRunStates: StateFlow<Map<String, AgentRunSnapshot>> = _liveRunStates.asStateFlow()

    fun setVibrate(on: Boolean) {
        _vibrate.value = on
        prefs?.edit()?.putBoolean("vibrate_on_complete", on)?.apply()
    }

    internal fun handleNotificationAction(action: String, conversationId: String) {
        // Reject older approval buttons as well: they never identified a particular request.
        if (action != AgentLiveUpdateNotification.ACTION_STOP || conversationId.isBlank()) return
        observation?.stopConversationFromNotification(conversationId)
    }

    @Synchronized
    fun start(application: Application, source: AgentRuntimeObservation) {
        if (started) return
        started = true
        app = application
        observation = source
        prefs = application.getSharedPreferences("chat_alerts", Context.MODE_PRIVATE)
        _vibrate.value = prefs?.getBoolean("vibrate_on_complete", true) ?: true
        _island.value = prefs?.getBoolean("task_island", true) ?: true
        _xiaomiCustomIsland.value = prefs?.getBoolean("xiaomi_custom_island", false) ?: false
        AgentLiveUpdateNotification.initialize(application)
        scope.launch { loop(source) }
    }

    /**
     * How long a chat must stay idle before it counts as finished. Claude's running flag is the turn itself (it only
     * clears at the turn's result), so a short wait is enough; Antigravity's can blink off between steps.
     */
    private fun settleMs(c: Conversation): Long = if (c.agent != AgentKind.AGY) 300L else 1200L

    private data class FrontendChatObservation(
        val conversation: Conversation?,
        val messages: List<ChatMessage>,
        val modelDisplayName: String,
        val isStreaming: Boolean
    )

    private suspend fun loop(source: AgentRuntimeObservation) {
        // all on one thread (see [scope]), so the maps need no locking
        val busyState = HashMap<String, Boolean>()
        val pending = HashMap<String, Job>()
        val lastActiveSnapshot = HashMap<String, AgentRunSnapshot>()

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

        val frontendFlow = combine(
            source.currentConversation,
            source.messages,
            source.currentModelDisplayName,
            source.isCurrentChatStreaming
        ) { currentConv, msgs, modelName, streaming ->
            FrontendChatObservation(currentConv, msgs, modelName, streaming)
        }

        // reacts the moment the frontend chat state, running flag, or activeRunStates changes
        combine(
            source.allConversations,
            source.systemConnectionState.map { it.isHubOnline }.distinctUntilChanged(),
            source.activeRunStates,
            frontendFlow,
            combine(island, xiaomiCustomIsland, ai.antigem.data.automation.AutomationControl.status) { a, b, phone -> Triple(a, b, phone) }
        ) { convs, hubOnline, runStates, frontend, _ ->
            Quad(convs, hubOnline, runStates, frontend)
        }.collect { (convs, hubOnline, runStates, frontend) ->
            val seen = HashSet<String>()
            val mergedStates = LinkedHashMap<String, AgentRunSnapshot>()
            val convById = convs.associateBy { it.id }

            val frontendConv = frontend.conversation
            val frontendSnapshot = frontendConv?.let { conv ->
                deriveFrontendSnapshot(
                    conversation = conv,
                    messages = frontend.messages,
                    isStreaming = frontend.isStreaming,
                    displayName = resolveDisplayName(conv, frontend.modelDisplayName)
                )
            }

            for (c in convs) {
                seen += c.id
                val displayName = resolveDisplayName(
                    conversation = c,
                    foregroundModelName = if (c.id == frontendConv?.id) frontend.modelDisplayName else ""
                )
                val backendSnapshot = runStates[c.id]
                val uiSnapshot = if (c.id == frontendConv?.id) frontendSnapshot else null
                val merged = mergeSnapshots(c, backendSnapshot, uiSnapshot, displayName)

                // the same signal the sidebar's running dot uses, unified with frontend & backend states
                val convBusy = (c.isRunning && (hubOnline || c.agent != AgentKind.AGY)) ||
                    (c.agent == AgentKind.AGY && hubOnline && c.notFullyIdle)
                val busy = if (merged != null && merged.phase != AgentRunPhase.IDLE) merged.isActive else convBusy

                if (merged != null && (merged.isActive || merged.phase != AgentRunPhase.IDLE)) {
                    mergedStates[c.id] = merged
                } else if (convBusy) {
                    val phase = if (c.runPhase.isActive) c.runPhase else AgentRunPhase.GENERATING
                    mergedStates[c.id] = AgentRunSnapshot(
                        conversationId = c.id,
                        agent = c.agent,
                        displayName = displayName,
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
                            val finishedSnapshot = lastActiveSnapshot.remove(c.id)
                            onFinished(c)
                            val remaining = activeSnapshotsForLiveUpdate()
                            if (remaining.isEmpty()) {
                                val phase = merged?.phase?.takeIf { it.isTerminal }
                                    ?: if (c.runStatus.contains("FAIL", ignoreCase = true) || c.runStatus.contains("ERROR", ignoreCase = true)) {
                                        AgentRunPhase.FAILED
                                    } else {
                                        AgentRunPhase.COMPLETED
                                    }
                                AgentLiveUpdateNotification.showFinished(
                                    app = app,
                                    agent = c.agent,
                                    phase = phase,
                                    conversationId = c.id,
                                    taskStartedAtMs = finishedSnapshot?.startedAtMs,
                                    displayName = finishedSnapshot?.displayName?.ifBlank { displayName } ?: displayName
                                )
                            } else {
                                AgentLiveUpdateNotification.update(app, remaining, source.allConversations.value)
                            }
                        }
                    }
                    else -> busyState.putIfAbsent(c.id, false)
                }
            }

            // Preserve any active foreground chat not yet listed in allConversations (e.g., brand-new draft turn)
            if (frontendConv != null && frontendConv.id !in mergedStates && frontendSnapshot?.isActive == true) {
                seen += frontendConv.id
                mergedStates[frontendConv.id] = frontendSnapshot
                lastActiveSnapshot[frontendConv.id] = frontendSnapshot
            }

            // Preserve any active backend run snapshots not yet reflected in allConversations
            for ((id, snapshot) in runStates) {
                if (id !in mergedStates && snapshot.isActive) {
                    val conv = convById[id] ?: frontendConv?.takeIf { it.id == id }
                    val displayName = conv?.let {
                        resolveDisplayName(it, if (it.id == frontendConv?.id) frontend.modelDisplayName else "")
                    }.orEmpty()
                    val enriched = if (displayName.isNotBlank() && snapshot.displayName.isBlank()) {
                        snapshot.copy(displayName = displayName)
                    } else snapshot
                    mergedStates[id] = enriched
                    lastActiveSnapshot[id] = enriched
                }
            }

            _liveRunStates.value = mergedStates
            pending.keys.filter { it !in seen }.forEach { pending.remove(it)?.cancel() }
            busyState.keys.retainAll(seen)
            lastActiveSnapshot.keys.retainAll { it in seen || mergedStates[it]?.isActive == true }
            val activeNow = activeSnapshotsForLiveUpdate()
            if (activeNow.isNotEmpty()) {
                AgentLiveUpdateNotification.update(app, activeNow, convs)
            }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun resolveDisplayName(conversation: Conversation, foregroundModelName: String): String {
        if (foregroundModelName.isNotBlank()) return foregroundModelName
        val provider = conversation.acpProviderName?.takeIf { it.isNotBlank() }
            ?: conversation.paseoProvider?.takeIf { it.isNotBlank() }
        val model = conversation.modelId.takeIf { it.isNotBlank() }?.substringAfterLast(':')
        return when {
            provider != null && model != null && !model.contains(provider, ignoreCase = true) -> "$provider · $model"
            model != null -> model
            provider != null -> provider
            else -> ""
        }
    }

    private fun mergeSnapshots(
        conversation: Conversation,
        backend: AgentRunSnapshot?,
        frontend: AgentRunSnapshot?,
        displayName: String
    ): AgentRunSnapshot? {
        if (backend == null && frontend == null) return null
        val base = when {
            backend == null -> frontend!!
            frontend == null -> backend
            // Prefer backend attention/plan/tool phases, but let frontend enrich generic IDLE/GENERATING
            backend.phase == AgentRunPhase.IDLE && frontend.isActive -> frontend
            backend.phase == AgentRunPhase.GENERATING && frontend.phase.isActive &&
                frontend.phase != AgentRunPhase.GENERATING && frontend.phase != AgentRunPhase.WAITING_MODEL ->
                backend.copy(
                    phase = frontend.phase,
                    targetObject = backend.targetObject ?: frontend.targetObject,
                    operationCounts = backend.operationCounts.ifEmpty { frontend.operationCounts }
                )
            else -> backend.copy(
                operationCounts = backend.operationCounts.ifEmpty { frontend.operationCounts },
                targetObject = backend.targetObject ?: frontend.targetObject
            )
        }
        val effectiveName = displayName.ifBlank { base.displayName }
        return if (base.displayName != effectiveName) base.copy(displayName = effectiveName) else base
    }

    /**
     * Derives a backend-agnostic [AgentRunSnapshot] directly from the unified frontend chat message list,
     * so every model/provider (including arbitrary ACP CLIs and future agents) gets Live Update feedback
     * without per-backend adapter code.
     */
    private fun deriveFrontendSnapshot(
        conversation: Conversation,
        messages: List<ChatMessage>,
        isStreaming: Boolean,
        displayName: String
    ): AgentRunSnapshot? {
        // A streaming update only needs this conversation's current turn.
        val assistantMessages = ArrayList<ChatMessage>()
        val tail = messages.listIterator(messages.size)
        var lastUserAt: Long? = null
        while (tail.hasPrevious()) {
            val message = tail.previous()
            if (message.conversationId != conversation.id) continue
            if (message.role == MessageRole.USER) {
                lastUserAt = message.createdAt
                break
            }
            if (message.role == MessageRole.ASSISTANT) assistantMessages.add(message)
        }
        // The status and operation summaries use the original order.
        assistantMessages.reverse()
        val allTools = assistantMessages.flatMap { it.toolCalls }

        val pendingApproval = allTools.lastOrNull {
            it.status.equals("PENDING", ignoreCase = true) || it.status.equals("AWAITING_APPROVAL", ignoreCase = true)
        }
        val pendingQuestion = allTools.lastOrNull {
            it.toolType == ToolType.ASK_CHOICE && it.status.equals("RUNNING", ignoreCase = true)
        }
        val runningTool = allTools.lastOrNull { it.status.equals("RUNNING", ignoreCase = true) }
        val streamingMsg = assistantMessages.lastOrNull { it.isStreaming }

        val active = isStreaming || streamingMsg != null || pendingApproval != null || pendingQuestion != null || runningTool != null
        if (!active) return null

        val phase = when {
            pendingApproval != null -> AgentRunPhase.WAITING_APPROVAL
            pendingQuestion != null -> AgentRunPhase.WAITING_INPUT
            runningTool != null -> AgentRunPhase.fromToolCategory(toolSemanticCategory(runningTool))
            streamingMsg != null && !streamingMsg.thoughtText.isNullOrBlank() && streamingMsg.content.isBlank() ->
                AgentRunPhase.THINKING
            streamingMsg != null && streamingMsg.content.isNotBlank() -> AgentRunPhase.GENERATING
            else -> AgentRunPhase.WAITING_MODEL
        }
        val counts = allTools
            .groupingBy(::toolSemanticCategory)
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { OperationSummaryCount(it.key, it.value) }
        val startedAt = assistantMessages.firstOrNull()?.createdAt?.takeIf { it > 0L }
            ?: lastUserAt?.takeIf { it > 0L }

        return AgentRunSnapshot(
            conversationId = conversation.id,
            agent = conversation.agent,
            displayName = displayName,
            phase = phase,
            targetObject = runningTool?.name?.takeIf { it.isNotBlank() },
            startedAtMs = startedAt,
            updatedAtMs = System.currentTimeMillis(),
            operationCounts = counts
        )
    }

    private fun toolSemanticCategory(tool: ToolCall): ToolSemanticCategory = when (tool.toolType) {
        ToolType.VIEW_FILE, ToolType.LIST_DIR -> ToolSemanticCategory.READ_FILE
        ToolType.GREP_SEARCH, ToolType.FIND -> ToolSemanticCategory.SEARCH
        ToolType.SEARCH_WEB, ToolType.READ_URL -> ToolSemanticCategory.WEB
        ToolType.EDIT_FILE -> ToolSemanticCategory.EDIT_FILE
        ToolType.BASH -> ToolSemanticCategory.RUN_COMMAND
        ToolType.MCP -> ToolSemanticCategory.MCP
        ToolType.ASK_CHOICE -> ToolSemanticCategory.INTERACTION
        ToolType.GENERATE_IMAGE -> ToolSemanticCategory.IMAGE
        else -> ToolSemanticCategory.OTHER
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
