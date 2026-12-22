package ai.antigem.data.agent.claude

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.local.LocalServerManager
import ai.antigem.core.resources.R
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextTokenGroup
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import ai.antigem.data.agent.claude.ClaudeChatBackend.*
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.APP_COMMANDS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.HIDDEN_COMMANDS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.IMAGE_TYPES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.INLINE_IMAGE_BYTES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.PERMISSION_MODES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.STARTUP_NOTICE_DELAY_MS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.TAG
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.providerOf
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.rawModel

private val seqGapBackoffMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
private const val TELEMETRY_THROTTLE_MS = 200L
private val IMMEDIATE_SYSTEM_SUBTYPES = setOf(
    "init",
    "status",
    "compact_boundary",
    "api_retry",
    "session_title_changed",
)

private fun isImmediateClaudeFrame(type: String, data: JsonObject): Boolean = when (type) {
    "result", "error", "control_request", "control_cancel_request", "user" -> true
    "assistant" -> (data["error"] as? JsonPrimitive)?.contentOrNull != null
    "system" -> data["subtype"]?.jsonPrimitive?.contentOrNull in IMMEDIATE_SYSTEM_SUBTYPES
    else -> false
}

/** Loads the session list and model info and keeps the list fresh (Claude Code is enabled). */
internal fun ClaudeChatBackend.startImpl() {
    if (loopJob?.isActive == true) return
    prefs.cachedInfo()?.let { applyInfo(it.copy(commands = emptyList())) }
    loopJob = backendScope.launch {
        refreshInfo(force = false)
        refreshProviders()
        loadChatDefaults()
        while (isActive) {
            refreshSessions()
            // The attached native stream already publishes the active turn's status.
            // Keep the faster catalog fallback for tasks without that stream.
            val focused = attachedId.takeIf { socketJob?.isActive == true && !AuthPreferences.isRemoteEndpoint() }
            delay(if (_conversations.value.any { it.isRunning && it.id != focused }) 5_000 else 30_000)
        }
    }
}

/** Claude Code was turned off: stop polling and forget its chats. */
internal fun ClaudeChatBackend.stopImpl() {
    loopJob?.cancel()
    loopJob = null
    attachedId?.let { localTeam.onSessionClosed(it) }
    detach()
    _conversations.value = emptyList()
    synchronized(localConversations) { localConversations.clear() }
}

// ------------------------------------------------------------------ AgentChatBackend

internal fun ClaudeChatBackend.startNewChatImpl() {
    val id = UUID.randomUUID().toString()
    val conv = Conversation(
        id = id,
        title = "New Chat",
        modelId = _selectedModelId.value,
        sessionId = id,
        workspaceUri = ai.antigem.data.agent.nativeDraftWorkspace(application),
        agent = AgentKind.CLAUDE
    )
    showConversation(conv, loading = false)
    applyChatDefaults()
    _cacheInfo.value = null
    _contextUsage.value = null
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    backendScope.launch(worker) {
        detachLocked()
        transcript.reset(id)
        attachedId = id
        publishQueue()
    }
}


/** Sets the folder of the fresh chat that was just started (nothing sent yet), without changing the active project. */
internal fun ClaudeChatBackend.setWorkspaceOfNewChatImpl(path: String) {
    val conv = store.currentConversation.value ?: return
    if (conv.agent != AgentKind.CLAUDE || _messages.value.isNotEmpty()) return
    val uri = ai.antigem.data.agent.appWorkspaceUri(application, path)
    val updated = conv.copy(workspaceUri = uri)
    store.currentConversation.value = updated
    upsertLocal(updated)
}

internal fun ClaudeChatBackend.selectConversationImpl(id: String) {
    val conv = _conversations.value.find { it.id == id }
        ?: Conversation(id = id, title = "Claude 聊天", sessionId = id, agent = AgentKind.CLAUDE, readOnly = ClaudeTranscript.isSubagentId(id))
    _contextUsage.value = null
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    showConversation(conv, loading = true)
    backendScope.launch(worker) {
        detachLocked()
        attachedId = id
        publishQueue()
        loadAndAttach(id)
    }
}



/** Check history and native process ownership before handing a saved chat to the TUI. */
internal suspend fun ClaudeChatBackend.verifyNativeTuiHandoffImpl(id: String): Result<Unit> = withContext(worker) {
    runCatching {
        fun current() = store.currentConversation.value?.let {
            it.id == id && it.agent == AgentKind.CLAUDE && !it.readOnly
        } == true && attachedId == id
        check(current() && !transcript.isTurnActive && !_isTurnActive.value &&
            !awaitingProcess && outbox.isEmpty() && transcript.pendingList().isEmpty()) {
            "Claude 会话尚未就绪或仍有待处理交互。"
        }
        val saved = client.listSessions().getOrThrow().sessions.firstOrNull { it.id == id }
        check(saved != null && !saved.subagent && !saved.busy && current() &&
            !transcript.isTurnActive && !_isTurnActive.value && !awaitingProcess &&
            outbox.isEmpty() && transcript.pendingList().isEmpty()) {
            "Claude 原生历史不存在或会话仍在运行，请打开独立终端。"
        }
        ai.antigem.data.local.RustClaudeRuntime.prepareNativeTuiHandoff(id)
        check(current() && !_isTurnActive.value) { "Claude 会话已切换。" }
        detachLocked()
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}


internal fun ClaudeChatBackend.retryConnectionsImpl() {
    backendScope.launch(worker) {
        val id = attachedId ?: return@launch
        if (store.currentConversation.value?.id != id) return@launch
        // a chat not on disk yet has no history to reload: just reconnect (its output is in the bridge buffer)
        if (isOnDisk(id)) loadAndAttach(id) else ensureConnected(id, isReconnect = true)
    }
    backendScope.launch { refreshSessions() }
}

internal fun ClaudeChatBackend.onAppForegroundedImpl() {
    backendScope.launch { refreshSessions() }
    backendScope.launch(worker) {
        val id = attachedId ?: return@launch
        val currentSocket = socket
        val staleLiveSocket = currentSocket != null && !currentSocket.isCurrent()
        if (socketJob?.isActive != true || staleLiveSocket) {
            if (socketJob?.isActive == true && staleLiveSocket) {
                connect(id, if (lastSeq >= 0) lastSeq + 1 else -1, isReconnect = true)
            } else if (isOnDisk(id)) {
                loadAndAttach(id)
            } else {
                ensureConnected(id, isReconnect = true)
            }
        }
    }
}


internal fun ClaudeChatBackend.isOnDisk(id: String) =
    _conversations.value.any { it.id == id } && synchronized(localConversations) { id !in localConversations }

/** Stops listening to the current chat (another agent's chat is being opened). */
internal fun ClaudeChatBackend.detachImpl() {
    _isStreaming.value = false
    _isTurnActive.value = false
    _runState.value = AgentRunSnapshot.IDLE
    _isLoadingConversation.value = false
    _pendingPermissions.value = emptyList()
    _contextUsage.value = null
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    backendScope.launch(worker) { detachLocked() }
}


// ------------------------------------------------------------------ socket

internal fun ClaudeChatBackend.showConversation(conv: Conversation, loading: Boolean) {
    // the chat being left keeps its controls for when it is opened again (its process may still run with them)
    store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE && it.id != conv.id }?.let { prev ->
        synchronized(chatControls) { chatControls[prev.id] = ChatControls(_selectedModelId.value, _effort.value, _thinkingEnabled.value) }
    }
    modeTouched = false
    controlsTouched = false
    _permissionMode.value = if (loading) "" else defaultPermissionMode
    _appliedEffort.value = null
    sessionFlags.value = SessionFlags()
    val remembered = synchronized(chatControls) { chatControls[conv.id] }
    if (remembered != null) {
        controlsTouched = true
        _selectedModelId.value = remembered.model
        _effort.value = remembered.effort
        _thinkingEnabled.value = remembered.thinking
    } else {
        _effort.value = configuredEffort(conv.modelId ?: chatDefaults.model ?: "default")
        _thinkingEnabled.value = chatDefaults.thinking
    }
    store.currentConversation.value = conv
    _messages.value = emptyList()
    _conversationError.value = null
    _isLoadingConversation.value = loading
    _isStreaming.value = false
    _isTurnActive.value = false
    _runState.value = AgentRunSnapshot.IDLE
    _pendingPermissions.value = emptyList()
    _needsLogin.value = false
}

internal suspend fun ClaudeChatBackend.loadAndAttach(id: String) {
    fun isSelected() = attachedId == id && store.currentConversation.value?.let {
        it.id == id && it.agent == AgentKind.CLAUDE
    } == true
    if (!isSelected()) return
    // The same Claude ID can be reopened while an earlier history read is suspended.
    val owner = Any()
    historyLoadOwner = owner
    fun ownsLoad() = historyLoadOwner === owner && isSelected()

    _isLoadingConversation.value = true
    val res = client.history(id)
    if (!ownsLoad()) return
    if (ClaudeTranscript.isSubagentId(id)) {
        res.onSuccess { h -> showSubagent(id, h, ::ownsLoad) }
            .onFailure { _isLoadingConversation.value = false; _conversationError.value = "无法加载子智能体：${it.message}" }
        return
    }
    res.onSuccess { h ->
        transcript.reset(id)
        h.entries.forEach { transcript.applyHistory(it) }
        transcript.finishHistory()
        lastSeq = h.state.buffer_start_seq - 1
        processLive = h.state.live
        transcript.permissionMode?.let { _permissionMode.value = it }
        // resuming a chat continues on the model it last used (a running process is checked once attached)
        if (!controlsTouched) {
            when {
                h.model_ref.isNotBlank() -> setSelectedModel(h.model_ref)
                providerOf(_selectedModelId.value).isNotEmpty() -> _selectedModelId.value = chatDefaults.model ?: "default"
            }
        }
        if (!h.state.live && !controlsTouched) transcript.sessionModel?.let { selectResolvedModel(it) }
        val newest = h.state.next_seq - 1
        if (h.state.live && newest >= h.state.buffer_start_seq) {
            // the rest of the chat is in the bridge buffer: keep the loading state until it is replayed
            replayUntilSeq = newest
            replayDeadline?.cancel()
            // safety net only: the replay normally ends within a moment
            replayDeadline = backendScope.launch(worker) {
                delay(3_000)
                if (attachedId == id) finishReplay()
            }
        } else {
            finishReplay()
        }
        if (!client.ownsRustChat(id) || h.state.live) connect(id, h.state.buffer_start_seq)
    }.onFailure {
        if (it.isBridgeUnreachable() && BridgeStartup.isStartingUp()) {
            // the app just started and the local server is not up yet: keep loading and try again
            backendScope.launch(worker) {
                delay(2_000)
                if (ownsLoad()) loadAndAttach(id)
            }
            return
        }
        _isLoadingConversation.value = false
        _conversationError.value = "无法加载 Claude 聊天：${it.message}"
    }
}

/**
 * A subagent's transcript, read-only: no process and no live connection (Claude cannot resume a subagent). While it
 * is running its transcript is read again every few seconds.
 */
private fun ClaudeChatBackend.showSubagent(id: String, h: ClaudeHistoryResponse, ownsLoad: () -> Boolean) {
    if (!ownsLoad()) return
    transcript.reset(id)
    h.entries.forEach { transcript.applyHistory(it) }
    transcript.finishHistory()
    processLive = false
    emitNow()
    _isLoadingConversation.value = false
    if (_conversations.value.find { it.id == id }?.isRunning != true) return
    backendScope.launch(worker) {
        delay(4_000)
        if (!ownsLoad()) return@launch
        refreshSessions()
        if (!ownsLoad()) return@launch
        val fresh = client.history(id).getOrNull() ?: return@launch
        showSubagent(id, fresh, ownsLoad)
    }
}

internal fun ClaudeChatBackend.finishReplay() {
    replayUntilSeq = null
    replayDeadline?.cancel()
    replayDeadline = null
    if (!transcript.isTurnActive) endCompactingNotice()
    emitNow()
    _isLoadingConversation.value = false
}

internal fun ClaudeChatBackend.ensureConnected(id: String, isReconnect: Boolean = false) {
    if (socketJob?.isActive == true) return
    if (client.ownsRustChat(id) && !awaitingProcess && !processLive && outbox.isEmpty()) return
    connect(id, if (lastSeq >= 0) lastSeq + 1 else -1, isReconnect = isReconnect)
}

internal fun ClaudeChatBackend.connect(id: String, since: Long, initialDelayMs: Long = 0L, isReconnect: Boolean = false) {
    socketJob?.cancel()
    socketJob = backendScope.launch(worker) {
        if (initialDelayMs > 0L) delay(initialDelayMs)
        var nextSince = since
        var backoffMs = 1_500L
        var reconnecting = isReconnect
        while (isActive && attachedId == id) {
            var terminal = false
            var flushedOutbox = false
            client.connect(id, nextSince, spawnConfig()).collect { ev ->
                when (ev) {
                    is ClaudeSocketEvent.Opened -> {
                        backoffMs = 1_500L
                        socket = ev.socket
                        while (outbox.isNotEmpty()) {
                            if (!ev.socket.send(outbox.first())) break
                            outbox.removeFirst()
                            flushedOutbox = true
                        }
                        if (outbox.isEmpty()) {
                            outboxWatchdogJob?.cancel()
                            outboxWatchdogJob = null
                        }
                    }
                    is ClaudeSocketEvent.Frame -> if (attachedId == id) {
                        handleFrame(ev.frame, staleAwaiting = reconnecting && !flushedOutbox && outbox.isEmpty())
                    }
                    is ClaudeSocketEvent.Closed -> {
                        socket = null
                        if (ev.error != null) Log.w(TAG, "socket closed: ${ev.error}")
                        terminal = ev.terminal
                        if (terminal && ev.error != null && attachedId == id) {
                            handleFrame(BridgeFrame(type = "bridge_error", error = ev.error))
                        }
                        if (terminal) {
                            outboxWatchdogJob?.cancel()
                            outboxWatchdogJob = null
                            outbox.clear()
                        }
                    }
                }
            }
            socket = null
            if (attachedId != id || terminal) break
            reconnecting = true
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
            nextSince = if (lastSeq >= 0) lastSeq + 1 else -1
        }
    }
}

internal fun ClaudeChatBackend.spawnConfig(mcpConfig: JsonObject? = null): BridgeConfigFrame {
    val conv = store.currentConversation.value
    val cwd = conv?.workspaceUri?.removePrefix("file://")?.takeIf { it.isNotBlank() }
    val dotProfile = ai.antigem.data.context.DotSessionProfileRegistry.resolve(conv)
    return BridgeConfigFrame(
        cwd = cwd,
        // always explicit, so the process runs exactly what the controls show ("default" clears an older choice)
        model = _selectedModelId.value.ifBlank { "default" },
        permission_mode = _permissionMode.value.takeIf { it.isNotBlank() && (modeTouched || userSelectedDefaultMode) },
        effort = _effort.value ?: "default",
        thinking = if (_thinkingEnabled.value) "on" else "off",
        mcp_config = if (dotProfile?.disableTools == true) null else mcpConfig,
        system_prompt = dotProfile?.systemPrompt?.takeIf { it.isNotBlank() },
        disallowed_tools = if (dotProfile?.disableTools == true) listOf("*") else null,
        disable_slash_commands = if (dotProfile?.disableTools == true) true else null,
        setting_sources = if (dotProfile?.disableTools == true) "user" else null,
    )
}

internal fun ClaudeChatBackend.handleFrame(frame: BridgeFrame, staleAwaiting: Boolean = false) {
    when (frame.type) {
        "bridge_line" -> {
            val seq = frame.seq ?: return
            if (seq <= lastSeq) return
            if (lastSeq >= 0 && seq > lastSeq + 1) {
                // frames were lost on the way: attach again from the first missing one with capped backoff
                // so an evicted seq gap never spins in a tight zero-delay loop.
                attachedId?.let { id ->
                    val delayMs = synchronized(seqGapBackoffMs) {
                        val next = seqGapBackoffMs[id]?.let { (it * 2).coerceAtMost(15_000L) } ?: 1_000L
                        seqGapBackoffMs[id] = next
                        next
                    }
                    Log.w(TAG, "missed frames ${lastSeq + 1}..${seq - 1}: re-attaching in ${delayMs}ms")
                    socket = null
                    connect(id, lastSeq + 1, initialDelayMs = delayMs)
                }
                return
            }
            attachedId?.let { synchronized(seqGapBackoffMs) { seqGapBackoffMs.remove(it) } }
            lastSeq = seq
            val data = frame.data
            val isReply = data?.get("type")?.jsonPrimitive?.contentOrNull == "control_response"
            if (isReply) deliverReply(data!!)
            val type = if (data != null && !isReply) transcript.applyLive(data) else ""
            // a queued message was delivered (its replay, or command_lifecycle started / completed / cancelled)
            when (type) {
                "command_lifecycle" -> {
                    val state = data?.get("state")?.jsonPrimitive?.contentOrNull
                    if (state != "queued") data?.get("command_uuid")?.jsonPrimitive?.contentOrNull?.let { dequeue(attachedId, it) }
                }
                "user" -> data?.get("uuid")?.jsonPrimitive?.contentOrNull?.let { dequeue(attachedId, it) }
            }
            // Only matching native UUIDs confirm the exact submitted prompt.
            val receiptId = when (type) {
                "user" -> data?.get("uuid")?.jsonPrimitive?.contentOrNull
                "command_lifecycle" -> if (data?.get("state")?.jsonPrimitive?.contentOrNull in setOf("started", "completed"))
                    data?.get("command_uuid")?.jsonPrimitive?.contentOrNull else null
                else -> null
            }
            receiptId?.let { uuid ->
                contextReceipts[uuid]?.takeIf { it.first == attachedId }?.let { (id, receipt) ->
                    contextReceipts.remove(uuid)
                    receipt(id)
                }
            }
            if (type == "command_lifecycle" && data?.get("state")?.jsonPrimitive?.contentOrNull == "cancelled")
                data?.get("command_uuid")?.jsonPrimitive?.contentOrNull?.let { contextReceipts.remove(it) }
            if (data != null && (type == "result" ||
                    (type == "system" && data["subtype"]?.jsonPrimitive?.contentOrNull == "init"))) {
                val fast = (data["fast_mode_state"] as? JsonPrimitive)?.contentOrNull
                if (fast in setOf("off", "on", "cooldown")) {
                    sessionFlags.value = sessionFlags.value.copy(fast = fast,
                        fastDisabledReason = (data["fast_mode_disabled_reason"] as? JsonPrimitive)?.contentOrNull)
                    _fastModeState.value = fast ?: "off"
                }
                if (type == "system" && data["subtype"]?.jsonPrimitive?.contentOrNull == "init") {
                    sessionFlags.value = sessionFlags.value.copy(reportsUnanswered =
                        (data["capabilities"] as? JsonArray).orEmpty().any {
                            it == JsonPrimitive("ask_user_question_unanswered_v1")
                        })
                }
            }
            val replayTarget = replayUntilSeq
            if (replayTarget != null) {
                // old output being replayed while the chat opens: track compaction/terminal state transitions
                // so replay never leaves stale compacting flags, then show the transcript once at the end.
                if (data != null && !isReply) {
                    when (type) {
                        "result" -> endCompactingNotice()
                        "system" -> when (data["subtype"]?.jsonPrimitive?.contentOrNull) {
                            "status" -> {
                                transcript.permissionMode?.let { _permissionMode.value = it }
                                if (data["status"]?.jsonPrimitive?.contentOrNull == "compacting") {
                                    _isCompacting.value = true
                                    _startupStatus.value = "正在压缩对话…"
                                } else endCompactingNotice()
                            }
                            "compact_boundary" -> {
                                endCompactingNotice()
                                val compactChatId = attachedId ?: store.currentConversation.value?.id
                                ai.antigem.data.context.GlobalContext.forget(compactChatId)
                                ai.antigem.data.memory.AgentMemory.resendAfterCompaction(compactChatId)
                                if (!compactChatId.isNullOrBlank()) synchronized(workspaceAgentsDelivered) { workspaceAgentsDelivered.remove(compactChatId) }
                                contextReceipts.clear()
                            }
                        }
                    }
                }
                if (seq >= replayTarget) finishReplay()
                return
            }
            if (data == null || isReply) return
            if (awaitingProcess && type != "stream_event" && type != "rate_limit_event" && type != "command_lifecycle") {
                awaitingProcess = false
                clearStartupNotice()
            }
            if (retryNoticeShown && (type == "stream_event" || type == "assistant" || type == "result")) {
                retryNoticeShown = false
                _startupStatus.value = null
            }
            when (type) {
                "result" -> {
                    queuedRestart?.let {
                        queuedRestart = null
                        restartOn(it)
                    }
                    endCompactingNotice()
                    requestTitleOnce()
                    scheduleTitleRefresh()
                    onTurnFinished()
                    refreshContextUsage()
                }
                "system" -> when (data["subtype"]?.jsonPrimitive?.contentOrNull) {
                    "api_retry" -> showRetryNotice(data)
                    "session_title_changed" -> {
                        val title = data["title"]?.jsonPrimitive?.contentOrNull?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }
                        val cur = store.currentConversation.value
                        if (!title.isNullOrBlank() && cur != null && cur.id == attachedId) {
                            store.currentConversation.value = cur.copy(title = title)
                            _conversations.updateConversationRow(cur.id) { it.copy(title = title) }
                            synchronized(localConversations) { localConversations[cur.id]?.let { localConversations[cur.id] = it.copy(title = title) } }
                        }
                    }
                    "init" -> {
                        processLive = true
                        transcript.permissionMode?.let { _permissionMode.value = it }
                        // confirm what the process really runs (not inline: the reply arrives on this worker)
                        backendScope.launch(worker) { syncApplied() }
                    }
                    "status" -> {
                        transcript.permissionMode?.let { _permissionMode.value = it }
                        if (data["status"]?.jsonPrimitive?.contentOrNull == "compacting") {
                            _isCompacting.value = true
                            _startupStatus.value = "正在压缩对话…"
                        } else endCompactingNotice()
                    }
                    "compact_boundary" -> {
                        endCompactingNotice()
                        // the chat's first message (with the app's global context) was summarized away: resend it next time
                        val compactChatId = attachedId ?: store.currentConversation.value?.id
                        ai.antigem.data.context.GlobalContext.forget(compactChatId)
                        ai.antigem.data.memory.AgentMemory.resendAfterCompaction(compactChatId)
                        if (!compactChatId.isNullOrBlank()) synchronized(workspaceAgentsDelivered) { workspaceAgentsDelivered.remove(compactChatId) }
                        contextReceipts.clear()
                    }
                }
            }
            if (isImmediateClaudeFrame(type, data)) emitNow() else messagePublisher.schedule()
        }
        "bridge_state" -> {
            val st = frame.state ?: return
            processLive = st.live
            if (!st.live) sessionFlags.value = SessionFlags()
            when (frame.event) {
                "attached" -> {
                    if (lastSeq >= 0 && lastSeq + 1 < st.buffer_start_seq) {
                        // output was dropped from the buffer while we were away: reload from the transcript
                        // (a chat not written to disk yet keeps what it shows)
                        val id = attachedId
                        if (id != null && isOnDisk(id)) {
                            backendScope.launch(worker) { loadAndAttach(id) }
                            return
                        }
                    }
                    // no process and nothing sent on this connection: a turn shown as running is over (the
                    // process exited while we were away). A just-sent message starts the process itself.
                    if (!st.live) {
                        endCompactingNotice()
                        if (staleAwaiting) awaitingProcess = false
                        if (!awaitingProcess) {
                            clearStartupNotice()
                            if (transcript.isTurnActive) transcript.endTurn()
                        }
                    }
                    if (replayUntilSeq != null && st.next_seq - 1 <= lastSeq) finishReplay()
                    // a running process may use other settings than this app last showed for the chat
                    if (st.live) backendScope.launch(worker) { syncApplied() }
                }
                "spawned" -> {
                    // only when the start-up notice is already shown (a slow start)
                    if (awaitingProcess && _startupStatus.value != null) _startupStatus.value = "Claude Code 正在启动…"
                }
                "exited" -> {
                    attachedId?.let { localTeam.onSessionClosed(it) }
                    sessionFlags.value = SessionFlags()
                    awaitingProcess = false
                    clearStartupNotice()
                    if (replayUntilSeq != null) finishReplay()
                    failReplies("Claude 进程已退出")
                    dropQueued("Claude Code 在送达前就停止了。")
                    val err = frame.error.orEmpty()
                    if (transcript.isTurnActive || (frame.exit_code ?: 0) != 0) {
                        if ((frame.exit_code ?: 0) != 0) {
                            transcript.addError("Claude Code 已停止", err.ifBlank { "claude 进程以代码 ${frame.exit_code} 退出。" })
                        }
                        transcript.endTurn()
                    }
                }
            }
            emitNow()
        }
        "bridge_error" -> {
            val err = frame.error.orEmpty()
            awaitingProcess = false
            clearStartupNotice()
            if (replayUntilSeq != null) finishReplay()
            failReplies(err)
            dropQueued(err)
            transcript.addError(
                if (err.contains("not found", ignoreCase = true)) "Claude Code 未安装" else "Claude Code 不可用",
                if (err.contains("not found", ignoreCase = true)) {
                    "请先前往「设置 › Claude Code › 账号与 CLI」完成安装。${if (err.isNotBlank()) "\n\n详情：$err" else ""}"
                } else {
                    "Claude Code 当前不可用，请检查运行环境或稍后重试。${if (err.isNotBlank()) "\n\n详情：$err" else ""}"
                }
            )
            transcript.endTurn()
            emitNow()
        }
    }
}

/** Localized retry notice from a `system/api_retry` line. */
internal fun ClaudeChatBackend.showRetryNotice(data: JsonObject) {
    val attempt = data["attempt"]?.jsonPrimitive?.intOrNull ?: return
    val max = data["max_retries"]?.jsonPrimitive?.intOrNull
    val delaySec = ((data["retry_delay_ms"]?.jsonPrimitive?.longOrNull ?: 0L) + 999) / 1000
    val status = data["error_status"]?.jsonPrimitive?.intOrNull
    val reason = when {
        status == 429 -> "请求频率受限（HTTP 429）"
        status == 401 || status == 403 -> "API 密钥被拒绝（HTTP $status）"
        status == 402 -> "计费或余额异常（HTTP 402）"
        status != null && status >= 500 -> "提供商服务异常（HTTP $status）"
        status != null -> "HTTP $status"
        else -> "无法连接提供商"
    }
    retryNoticeShown = true
    _startupStatus.value = "提供商出错：$reason。${delaySec} 秒后重试 · 第 $attempt 次${if (max != null) "，共 $max 次" else ""}"
}

internal fun ClaudeChatBackend.clearStartupNotice() {
    startupNoticeJob?.cancel()
    startupNoticeJob = null
    _isCompacting.value = false
    _startupStatus.value = null
}

internal fun ClaudeChatBackend.endCompactingNotice() {
    if (!_isCompacting.value) return
    _isCompacting.value = false
    _startupStatus.value = null
}

internal fun ClaudeChatBackend.deliverReply(data: JsonObject) {
    val ev = runCatching { ClaudeJson.decodeFromJsonElement<ClaudeControlResponseEvent>(data) }.getOrNull() ?: return
    replies.remove(ev.response.request_id)?.complete(ev.response)
}

internal fun ClaudeChatBackend.failReplies(error: String) {
    replies.values.forEach { it.complete(ClaudeControlResponseInner(subtype = "bridge_error", error = error)) }
    replies.clear()
}

/** Sends a control request and waits for its reply (null on timeout). Starts the process if needed. */
internal suspend fun ClaudeChatBackend.request(body: ClaudeControlRequestBody, timeoutMs: Long = 30_000,
    liveOnly: Boolean = false): ClaudeControlResponseInner? {
    val owner = attachedId ?: return null
    if (client.ownsRustChat(owner)) {
        if (!processLive || socket == null) return null
        return client.requestControl(owner, body, timeoutMs).getOrElse {
            ClaudeControlResponseInner(subtype = if (liveOnly) "bridge_error" else "error", error = it.message)
        }
    }
    val id = "app_${UUID.randomUUID()}"
    val deferred = CompletableDeferred<ClaudeControlResponseInner>()
    replies[id] = deferred
    val payload = ClaudeJson.encodeToString(ClaudeControlRequest(request_id = id, request = body))
    return try {
        if (liveOnly) {
            if (socket?.send(payload) != true) return null
        } else send(payload)
        // The reply arrives on this same worker: wait without blocking it.
        val reply = withContext(Dispatchers.IO) { withTimeoutOrNull(timeoutMs) { deferred.await() } }
        if (!liveOnly && reply?.subtype == "bridge_error") reply.copy(subtype = "error") else reply
    } finally {
        replies.remove(id)
    }
}

internal fun ClaudeChatBackend.send(text: String) {
    val s = socket
    if (s != null && s.send(text)) return
    outbox.addLast(text)
    val id = attachedId
    if (id != null && (socketJob?.isActive != true || (s != null && !s.isCurrent()))) {
        connect(id, if (lastSeq >= 0) lastSeq + 1 else -1, isReconnect = true)
    }
    outboxWatchdogJob?.cancel()
    outboxWatchdogJob = backendScope.launch(worker) {
        delay(25_000L)
        if (outbox.isNotEmpty() && attachedId == id) {
            outbox.clear()
            socketJob?.cancel()
            socketJob = null
            socket?.close()
            socket = null
            awaitingProcess = false
            clearStartupNotice()
            transcript.addError("连接已断开", "Claude Code 重连超时，请重试发送。")
            transcript.endTurn()
            emitNow()
        }
        outboxWatchdogJob = null
    }
}

internal fun ClaudeChatBackend.sendControl(body: ClaudeControlRequestBody) {
    send(ClaudeJson.encodeToString(ClaudeControlRequest(request_id = "app_${UUID.randomUUID()}", request = body)))
}

internal fun ClaudeChatBackend.respond(requestId: String, result: ClaudePermissionResult): Boolean {
    // A permission response belongs to this live request, not the reconnecting prompt outbox.
    val sent = socket?.send(ClaudeJson.encodeToString(ClaudeControlResponse(
        ClaudeControlResponseBody(request_id = requestId, response = result)))) == true
    if (!sent) _controlMessages.tryEmit("Claude Code 连接尚未恢复，未发送此次回答或审批。")
    return sent
}

internal fun ClaudeChatBackend.detachLocked() {
    _rateLimits.value = emptyMap()
    supersededLimits = null
    _needsLogin.value = false
    contextReceipts.clear()
    socketJob?.cancel()
    socketJob = null
    socket?.close()
    socket = null
    messagePublisher.cancel()
    outboxWatchdogJob?.cancel()
    outboxWatchdogJob = null
    outbox.clear()
    failReplies("chat closed")
    attachedId?.let { synchronized(seqGapBackoffMs) { seqGapBackoffMs.remove(it) } }
    attachedId = null
    historyLoadOwner = null
    lastSeq = -1
    processLive = false
    sessionFlags.value = SessionFlags()
    awaitingProcess = false
    clearStartupNotice()
    replayUntilSeq = null
    replayDeadline?.cancel()
    replayDeadline = null
    lastTelemetryEmitAtMs = 0L
    lastTelemetryConversationId = null
    lastTelemetryTurnActive = null
}

internal fun ClaudeChatBackend.emitNow(forceTelemetry: Boolean = true) {
    messagePublisher.cancel()
    if (replayUntilSeq != null) return
    val id = attachedId ?: return
    if (store.currentConversation.value?.id != id) return
    val msgs = transcript.toChatMessages()
    _messages.value = msgs
    val active = transcript.isTurnActive
    val runSnapshot = transcript.runSnapshot(_isCompacting.value)
    if (_runState.value != runSnapshot) _runState.value = runSnapshot
    if (_isTurnActive.value != active) _isTurnActive.value = active
    val streaming = active && !transcript.hasPending()
    if (_isStreaming.value != streaming) _isStreaming.value = streaming
    val pending = transcript.pendingList().filter { it.toolName != "AskUserQuestion" }
    if (_pendingPermissions.value != pending) _pendingPermissions.value = pending
    val needsLogin = transcript.needsLogin
    if (_needsLogin.value != needsLogin) _needsLogin.value = needsLogin

    // Slow-lane telemetry: throttle to >= 200ms during active streaming ticks,
    // and always flush on explicit immediate calls, conversation switch, or turn completion/boundary.
    val nowMs = android.os.SystemClock.elapsedRealtime()
    val turnBoundary = active != lastTelemetryTurnActive || !active
    val conversationChanged = id != lastTelemetryConversationId
    val shouldFlushTelemetry = forceTelemetry ||
        turnBoundary ||
        conversationChanged ||
        lastTelemetryEmitAtMs == 0L ||
        nowMs - lastTelemetryEmitAtMs >= TELEMETRY_THROTTLE_MS
    if (shouldFlushTelemetry) {
        lastTelemetryEmitAtMs = nowMs
        lastTelemetryConversationId = id
        lastTelemetryTurnActive = active
        _conversations.updateConversationRow(id) { if (it.isRunning == active) it else it.copy(isRunning = active) }
        val cache = transcript.cacheInfo
        if (_cacheInfo.value != cache) _cacheInfo.value = cache
        // identity check: each rate-limit event builds a new map, so only the dropped one stays hidden
        val limits = transcript.rateLimits.takeUnless { it === supersededLimits }.orEmpty()
        if (_rateLimits.value != limits) _rateLimits.value = limits
        if (transcript.sessionCostUsd > 0 && _sessionCost.value != transcript.sessionCostUsd) {
            _sessionCost.value = transcript.sessionCostUsd
        }
        transcript.sessionModel?.let { if (_activeModel.value != it) _activeModel.value = it }
        val summary = transcript.buildSessionUsageSummary(id)
        if (_sessionUsage.value != summary) _sessionUsage.value = summary
        publishContextState()
    }
}

internal fun ClaudeChatBackend.publishContextState() {
    val now = System.currentTimeMillis()
    val usage = _contextUsage.value
    val activeModelId = _activeModel.value?.takeIf { it.isNotBlank() }
        ?: _selectedModelId.value.takeIf { it.isNotBlank() }
    val compacting = _isCompacting.value
    val compactions = transcript.compactionCount
    if (usage != null && (usage.totalTokens > 0 || usage.maxTokens > 0 || usage.categories.isNotEmpty())) {
        val groups = usage.categories
            .filter { it.tokens > 0 && it.kind != "free" && !it.name.startsWith("Free space", ignoreCase = true) }
            .map {
                ContextTokenGroup(
                    name = it.name,
                    tokens = it.tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    category = it.kind ?: it.name
                )
            }
        _contextState.value = ContextWindowState(
            currentTokens = if (usage.totalTokens > 0) {
                MetricValue.exact(usage.totalTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
            } else MetricValue.unknown(),
            maxContextTokens = if (usage.maxTokens > 0) {
                MetricValue.exact(usage.maxTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
            } else MetricValue.unknown(),
            isCompacting = compacting,
            compactionCount = compactions,
            tokenGroups = groups,
            modelId = activeModelId,
            updatedAtMs = now
        )
        return
    }
    val recache = _cacheInfo.value?.recacheTokens?.takeIf { it > 0 }
    val configuredMax = contextLengthOf(_selectedModelId.value).takeIf { it > 0 }
        ?: _availableModels.value.find { it.id == _selectedModelId.value }?.nativeMaxTokens?.toLong()?.takeIf { it > 0 }
    if (recache == null && configuredMax == null && !compacting && compactions == 0) {
        _contextState.value = ContextWindowState.EMPTY
        return
    }
    _contextState.value = ContextWindowState(
        currentTokens = if (recache != null) {
            MetricValue.lastKnown(recache.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
        } else MetricValue.unknown(),
        maxContextTokens = if (configuredMax != null) {
            MetricValue.exact(configuredMax.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
        } else MetricValue.unknown(),
        isCompacting = compacting,
        compactionCount = compactions,
        modelId = activeModelId,
        updatedAtMs = now
    )
}
