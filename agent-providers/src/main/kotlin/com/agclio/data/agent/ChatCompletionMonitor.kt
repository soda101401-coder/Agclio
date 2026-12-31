package com.agclio.data.agent

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import com.agclio.data.history.UnifiedConversationStore
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.data.session.SessionRunOwner
import com.agclio.data.session.alertReceiptKey
import kotlinx.coroutines.withContext
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.OperationSummaryCount
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolSemanticCategory
import com.agclio.domain.model.ToolType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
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

data class ChatTurnCompletion(
    val conversation: Conversation,
    val run: AgentRunSnapshot,
    val legacyHistoryScope: String? = null,
    val owner: SessionRunOwner? = null,
    val notifyUser: Boolean = true,
)

/** Presents live activity and announces confirmed native turn outcomes, not loss of activity. */
object ChatCompletionMonitor {
    // one thread: the monitor's state is only touched from here
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var started = false
    private var observedSource: AgentRuntimeObservation? = null
    private var observationJob: Job? = null
    private var prefs: android.content.SharedPreferences? = null
    private lateinit var app: Application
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
        AgentLiveUpdateLayout(context).focusPresentation().allowed

    private val _events = MutableSharedFlow<ChatTurnCompletion>(extraBufferCapacity = 8)
    /** A chat that has just finished working. */
    val events: SharedFlow<ChatTurnCompletion> = _events.asSharedFlow()

    private val _liveRunStates = MutableStateFlow<Map<SessionRunOwner, AgentRunSnapshot>>(emptyMap())
    /** Live backend phases enriched with frontend presentation and native catalog activity. */
    val liveRunStates: StateFlow<Map<SessionRunOwner, AgentRunSnapshot>> = _liveRunStates.asStateFlow()

    suspend fun claimAttention(context: Context, owner: SessionRunOwner, requestId: String): Boolean =
        withContext(Dispatchers.IO) {
            DeveloperAlertReceipts.claim(context, owner.alertReceiptKey("attention", requestId))
        }

    fun setVibrate(on: Boolean) {
        _vibrate.value = on
        prefs?.edit()?.putBoolean("vibrate_on_complete", on)?.apply()
    }

    @Synchronized
    fun start(application: Application, source: AgentRuntimeObservation) {
        if (observedSource === source && observationJob?.isActive == true) return
        val previous = observationJob
        previous?.cancel()
        if (!started) {
            started = true
            app = application
            prefs = application.getSharedPreferences("chat_alerts", Context.MODE_PRIVATE)
            _vibrate.value = prefs?.getBoolean("vibrate_on_complete", true) ?: true
            _island.value = prefs?.getBoolean("task_island", true) ?: true
            _xiaomiCustomIsland.value = prefs?.getBoolean("xiaomi_custom_island", false) ?: false
            AgentLiveUpdateNotification.initialize(application)
        }
        observedSource = source
        observationJob = scope.launch {
            previous?.join()
            _liveRunStates.value = emptyMap()
            com.agclio.data.local.RuntimeBindingInventory.setActiveAgentWork("live_island", false)
            // A notification from a disposed observer/process has no active owner.
            AgentLiveUpdateNotification.update(app, emptyList())
            loop(source)
        }
    }

    // During this settle window a later native result for the same turn can correct the first observation.
    private fun settleMs(c: Conversation): Long = if (c.agent != AgentKind.AGY) 300L else 1200L

    private data class FrontendChatObservation(
        val conversation: Conversation?,
        val messages: List<ChatMessage>,
        val modelDisplayName: String,
        val isStreaming: Boolean
    )

    private suspend fun loop(source: AgentRuntimeObservation) = coroutineScope {
        val turns = HashMap<SessionRunOwner, ChatCompletionTurns>()
        val pending = HashMap<SessionRunOwner, Pair<ChatCompletionTurns.Turn, Job>>()
        var hasPostedActivity = false
        var terminalOwner: SessionRunOwner? = null

        fun updateLiveNotification() {
            val states = _liveRunStates.value
            val counts = states.keys.groupingBy { it.key.conversationId }.eachCount()
            val active = states.filter { (owner, run) ->
                run.isActive && source.activeRunStates.value.isCurrent(owner) && counts[owner.key.conversationId] == 1 &&
                    source.allConversations.value.count { it.id == owner.key.conversationId } <= 1
            }.values.toList()
            com.agclio.data.local.RuntimeBindingInventory.setActiveAgentWork("live_island", states.any { (owner, run) ->
                run.isActive && source.activeRunStates.value.isCurrent(owner)
            })
            val terminalInvalid = terminalOwner?.let { !source.activeRunStates.value.isCurrent(it) } == true
            if (active.isNotEmpty() || terminalInvalid || (hasPostedActivity && pending.isEmpty())) {
                terminalOwner = null
                AgentLiveUpdateNotification.update(app, active, source.allConversations.value)
                hasPostedActivity = active.isNotEmpty()
            }
        }

        val frontendFlow = combine(
            source.currentConversation,
            source.messages,
            source.currentModelDisplayName,
            source.isCurrentChatStreaming
        ) { currentConv, msgs, modelName, streaming ->
            FrontendChatObservation(currentConv, msgs, modelName, streaming)
        }

        combine(
            source.allConversations,
            source.systemConnectionState.map { it.isHubOnline }.distinctUntilChanged(),
            source.activeRunStates,
            frontendFlow,
            combine(island, xiaomiCustomIsland, com.agclio.data.automation.AutomationControl.status) { a, b, phone -> Triple(a, b, phone) }
        ) { convs, hubOnline, runStates, frontend, _ ->
            Quad(convs, hubOnline, runStates, frontend)
        }.collect { (conversations, hubOnline, runStates, frontend) ->
            val catalog = conversations.mapNotNull { c -> runStates.owner(c)?.takeIf {
                it.key in runStates.catalogKeys || it in runStates.runs
            }?.let { it to c } }.toMap()
            val mergedStates = LinkedHashMap<SessionRunOwner, AgentRunSnapshot>()
            val frontendConv = frontend.conversation
            val frontendOwner = frontendConv?.let(runStates::owner)
            val extraFrontendConversation = frontendConv?.takeIf {
                frontendOwner != null && frontendOwner in runStates.runs && frontendOwner !in catalog
            }
            fun isKnownConversation(owner: SessionRunOwner) = owner in catalog || (extraFrontendConversation != null && frontendOwner == owner)
            val frontendSnapshot = frontendConv?.let { conv ->
                deriveFrontendSnapshot(
                    conversation = conv,
                    messages = frontend.messages,
                    isStreaming = frontend.isStreaming,
                    displayName = resolveDisplayName(conv, frontend.modelDisplayName)
                )
            }

            fun collectConversation(c: Conversation) {
                val owner = runStates.owner(c) ?: return
                val displayName = resolveDisplayName(
                    conversation = c,
                    foregroundModelName = if (owner == frontendOwner) frontend.modelDisplayName else ""
                )
                val turn = turns.getOrPut(owner) { ChatCompletionTurns() }
                val native = runStates[owner]?.copy(agent = c.agent)
                turn.observe(native)
                val backendSnapshot = native?.takeUnless {
                    it.terminalConfirmed && !turn.matches(it)
                }
                val uiSnapshot = if (owner == frontendOwner) frontendSnapshot else null
                val merged = mergeSnapshots(native, uiSnapshot?.takeIf { native?.isActive == true }, displayName)
                val agyHub = c.agent == AgentKind.AGY && c.acpProvider == null
                val convBusy = if (agyHub) hubOnline && (c.isRunning || c.notFullyIdle) else c.isRunning

                if (merged != null && (merged.isActive || merged.phase != AgentRunPhase.IDLE)) {
                    mergedStates[owner] = merged
                } else if (native == null && convBusy && turn.catalogMayStillBeActive(c.updatedAt)) {
                    val phase = if (c.runPhase.isActive) c.runPhase else AgentRunPhase.GENERATING
                    mergedStates[owner] = AgentRunSnapshot(
                        conversationId = c.id,
                        agent = c.agent,
                        displayName = displayName,
                        phase = phase,
                        label = c.runSummary.orEmpty(),
                        updatedAtMs = c.updatedAt
                    )
                }

                val qualified = turn.candidate(backendSnapshot)
                if (pending[owner]?.first != qualified) {
                    pending.remove(owner)?.second?.cancel()
                    if (qualified != null) {
                        // Associate the mirror scope with this candidate before its delayed completion.
                        // Rust-owned turns already persist natively and require no UI mirror.
                        val legacyHistoryScope = runCatching {
                            if (source.ownsLegacyConversationHistory(c)) UnifiedConversationStore.storageScope() else null
                        }.getOrNull()
                        pending[owner] = qualified to launch {
                            delay(settleMs(c))
                            pending.remove(owner)
                            // Read the source, not the merged phase captured before the delay.
                            val latestDirectory = source.activeRunStates.value
                            if (!latestDirectory.isCurrent(owner)) {
                                updateLiveNotification()
                                return@launch
                            }
                            val latest = latestDirectory[owner]?.copy(agent = c.agent)
                            turn.observe(latest)
                            val conv = source.allConversations.value.firstOrNull { latestDirectory.owner(it) == owner }
                                ?: source.currentConversation.value?.takeIf { latestDirectory.owner(it) == owner }
                            val finished = turn.finish(qualified, latest, conv?.updatedAt)
                            if (finished != null && conv != null && finished.agent == conv.agent) {
                                val dotOwned = com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(app)
                                    .isKnownDotConversation(conv)
                                val notify = !dotOwned && withContext(Dispatchers.IO) {
                                    DeveloperAlertReceipts.claim(app, owner.alertReceiptKey("terminal", qualified.id))
                                }
                                onFinished(ChatTurnCompletion(conv, finished, legacyHistoryScope?.takeIf {
                                    legacyHistorySourceMatches(c, conv, rustOwned = false)
                                }, owner, notifyUser = notify), notifyTaskCompletion = notify)
                                if (notify && _liveRunStates.value.values.none { it.isActive }) {
                                    AgentLiveUpdateNotification.showFinished(
                                        app, finished.agent, finished.phase, c.id, finished.startedAtMs,
                                        displayName.ifBlank { finished.displayName }
                                    )
                                    terminalOwner = owner
                                    hasPostedActivity = false
                                }
                            }
                            updateLiveNotification()
                        }
                    }
                }
            }

            catalog.values.forEach(::collectConversation)
            extraFrontendConversation?.let(::collectConversation)

            for ((owner, snapshot) in runStates.runs) {
                if (!isKnownConversation(owner) && snapshot.isActive) {
                    turns.getOrPut(owner) { ChatCompletionTurns() }.observe(snapshot)
                    if (owner.key.conversationId.isNotBlank()) mergedStates[owner] = snapshot
                }
            }

            _liveRunStates.value = mergedStates
            pending.keys.filterNot(::isKnownConversation).forEach { pending.remove(it)?.second?.cancel() }
            turns.keys.removeAll { !isKnownConversation(it) && it !in runStates.runs }
            updateLiveNotification()
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun resolveDisplayName(conversation: Conversation, foregroundModelName: String): String {
        if (foregroundModelName.isNotBlank()) return foregroundModelName
        val provider = conversation.acpProviderName?.takeIf { it.isNotBlank() }
        val model = conversation.modelId.takeIf { it.isNotBlank() }?.substringAfterLast(':')
        return when {
            provider != null && model != null && !model.contains(provider, ignoreCase = true) -> "$provider · $model"
            model != null -> model
            provider != null -> provider
            else -> ""
        }
    }

    private fun mergeSnapshots(
        backend: AgentRunSnapshot?,
        frontend: AgentRunSnapshot?,
        displayName: String
    ): AgentRunSnapshot? {
        if (backend == null && frontend == null) return null
        val base = when {
            backend == null -> frontend!!
            frontend == null -> backend
            // Rust owns the phase. The frontend can enrich detail labels, never resurrect a run.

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
    internal fun deriveFrontendSnapshot(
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
            if (message.role == MessageRole.USER && !message.isSupplement) {
                lastUserAt = message.createdAt
                break
            }
            if (message.role == MessageRole.ASSISTANT) assistantMessages.add(message)
        }
        // The status and operation summaries use the original order.
        assistantMessages.reverse()
        val allTools = assistantMessages.singleOrNull()?.toolCalls ?: assistantMessages.flatMap { it.toolCalls }

        val pendingApproval = allTools.lastOrNull {
            ExecutionState.fromLegacyStatus(it.status) == ExecutionState.WAITING_APPROVAL ||
                it.status.equals("PENDING", ignoreCase = true) || it.status.equals("AWAITING_APPROVAL", ignoreCase = true)
        }
        val pendingQuestion = allTools.lastOrNull {
            it.toolType == ToolType.ASK_CHOICE &&
                (ExecutionState.fromLegacyStatus(it.status) == ExecutionState.WAITING_INPUT ||
                    it.status.equals("RUNNING", ignoreCase = true))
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

    private fun onFinished(completion: ChatTurnCompletion, notifyTaskCompletion: Boolean) {
        // DOT public message delivery owns alerting. Keep completion events for existing
        // history/memory consumers, but a hidden native child cannot send its own task alert.
        if (notifyTaskCompletion && _vibrate.value) buzz()
        if (!_events.tryEmit(completion)) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { _events.emit(completion) }
        }
    }

    @Suppress("DEPRECATION")
    private fun buzz() {
        runCatching {
            val v = app.getSystemService(Vibrator::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(28, 60)) else v.vibrate(28)
        }
    }
}
