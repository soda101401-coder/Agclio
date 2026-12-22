package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.chat.ingestBackfilledHistory
import ai.antigem.domain.chat.missingHistoryPrefixCount
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.util.Log
import java.util.UUID
import ai.antigem.domain.model.AgentKind

private val CLOUD_INITIAL_404_RETRY_DELAYS_MS = longArrayOf(150L, 300L, 500L, 750L, 1_000L)

private fun isTransientNotFoundError(rawErr: String): Boolean =
    rawErr.contains("404") ||
        rawErr.contains("NOT_FOUND", ignoreCase = true) ||
        rawErr.contains("not found", ignoreCase = true)

/** startCascade failed only because the hub already has a chat with that id. */
internal fun AgyChatBackend.isAlreadyOnHub(err: String?): Boolean = err?.contains("already exists", ignoreCase = true) == true

/** The `Model` number of the model picked for the chat on screen (0 = not known), for voice calls. */
internal fun AgyChatBackend.startPersistentStreamImpl(conversationId: String) {
    Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] convId=$conversationId, current activeId=$activeStreamConversationId, jobActive=${persistentStreamJob?.isActive}")
    if (conversationId.isBlank()) return

    // Another agent's chat is on screen: never stream it from the AGY hub
    if (_currentConversation.value?.let {
        it.id == conversationId && (it.agent != AgentKind.AGY || it.acpProvider != null || it.paseo)
    } == true) return

    // Brand new unsaved conversation: do not fetch trajectory from backend
    val isNewUnsaved = (_currentConversation.value?.id == conversationId && _currentConversation.value?.title == "New Chat" && _messages.value.isEmpty()) && !_conversations.value.any { it.id == conversationId }
    if (isNewUnsaved) {
        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Skipped: $conversationId is a brand new unsaved chat")
        _isLoadingConversation.value = false
        _conversationError.value = null
        return
    }

    val streamConversation = _currentConversation.value?.takeIf { it.id == conversationId }
        ?: _conversations.value.find { it.id == conversationId }
    if (!localCascadeMatches(conversationId, streamConversation?.isCloud == true)) {
        _isLoadingConversation.value = false
        _conversationError.value = "AGY 会话所属环境尚未连接或无法确认。"
        return
    }

    if (activeStreamConversationId == conversationId && persistentStreamJob?.isActive == true) {
        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Already actively running for $conversationId")
        return
    }

    persistentStreamJob?.cancel()
    activeStreamConversationId = conversationId
    currentTurnStartStep = 0
    totalStepsCount = 0

    if (_messages.value.isEmpty()) {
        _isLoadingConversation.value = true
        _conversationError.value = null
    }

    val streamWorker = Dispatchers.IO.limitedParallelism(1)
    persistentStreamJob = backendScope.launch(streamWorker) {
        val hubUrl = AuthPreferences.currentHubUrl
        var isFirstChunk = true
        val lastFrameAtMs = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
        var lastRehydrateAtMs = 0L

        if (trajectoryEngine.conversationId != conversationId || _messages.value.isEmpty()) {
            trajectoryEngine.reset(conversationId)
        }

        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Starting loop for $conversationId on $hubUrl")

        val isCloudConv = streamConversation?.isCloud == true
        var cloudInitial404Retries = 0
        var historyBackfillAttempted = false
        var backoffMs = 1_000L
        while (currentCoroutineContext().isActive && activeStreamConversationId == conversationId) {
            var rehydrateRequested = false
            var streamFailure: Exception? = null
            try {
                kotlinx.coroutines.coroutineScope {
                    var latestTurns: List<ChatTurn>? = null
                    var pendingHistoryChunk = false
                    var hasUnpublishedFrame = false
                    var frameRevision = 0L
                    var lastPublishedRevision = -1L
                    var lastSlowLaneAtMs = 0L
                    var lastPublishedRunning: Boolean? = null
                    var lastPublishedWaiting: Boolean? = null
                    var lastPublishedFullyIdle: Boolean? = null
                    val slowLaneIntervalMs = 200L

                    suspend fun publishState(forceSlowLane: Boolean = false) {
                        if (activeStreamConversationId != conversationId) return
                        val historyChunk = pendingHistoryChunk
                        val rev = frameRevision
                        if (!historyChunk && !forceSlowLane && rev == lastPublishedRevision && !hasUnpublishedFrame) {
                            return
                        }
                        val turns = latestTurns ?: trajectoryEngine.getTurns()
                        val msgs = trajectoryEngine.toChatMessages(conversationId, turns)
                        val isRunning = trajectoryEngine.isRunning
                        val isWaiting = trajectoryEngine.isWaitingInteraction
                        val fullyIdle = trajectoryEngine.fullyIdle
                        val turnBoundary = historyChunk ||
                            fullyIdle != lastPublishedFullyIdle ||
                            (!isRunning && lastPublishedRunning == true) ||
                            (isWaiting && lastPublishedWaiting != true)
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        val runSlowLane = forceSlowLane ||
                            turnBoundary ||
                            lastSlowLaneAtMs == 0L ||
                            nowMs - lastSlowLaneAtMs >= slowLaneIntervalMs
                        if (runSlowLane) lastSlowLaneAtMs = nowMs

                        pendingHistoryChunk = false
                        hasUnpublishedFrame = false
                        lastPublishedRevision = rev
                        lastPublishedRunning = isRunning
                        lastPublishedWaiting = isWaiting
                        lastPublishedFullyIdle = fullyIdle

                        withContext(Dispatchers.Main) {
                            if (activeStreamConversationId != conversationId) return@withContext
                            if (_isServerOnline.value != true) _isServerOnline.value = true
                            if (_conversationError.value != null) _conversationError.value = null
                            if (_isLoadingConversation.value) _isLoadingConversation.value = false
                            if (_isReconnecting.value) _isReconnecting.value = false

                            val streaming = isRunning && !isWaiting
                            if (_isStreaming.value != streaming) _isStreaming.value = streaming
                            val nextStreamRun = StreamRunState(conversationId, isRunning, fullyIdle)
                            if (_streamRun.value != nextStreamRun) _streamRun.value = nextStreamRun
                            // SSOT: reconcile optimistic send atomically with _messages in the same Main commit
                            _optimisticSend.value?.let { o ->
                                // the sent message started (loop running) or already finished (its step is there)
                                if (o.conversationId == conversationId && (isRunning || trajectoryEngine.hasSeenClientTag(o.tag))) {
                                    clearOptimisticSend()
                                }
                            }
                            if (runSlowLane) refreshQueuedMessages(conversationId)

                            Log.d("CHAT_OPEN_DEBUG", "✨ [ChatViewModel State Update] convId=$conversationId, turnsCount=${turns.size}, msgsCount=${msgs.size}, isRunning=$isRunning, isWaiting=$isWaiting")

                            _messages.value = msgs
                            if (runSlowLane || pendingSupplements.value.isNotEmpty()) {
                                reconcileSupplements(conversationId, msgs)
                                settleSupplementAfterIdle(conversationId, fullyIdle)
                            }
                            if (historyChunk) adoptChatModelFromHistory(conversationId, msgs)
                        }
                    }

                    val messagePublisher = AgentCoalescingTask(
                        scope = this,
                        context = streamWorker,
                        intervalMs = 33L,
                        action = { publishState(forceSlowLane = false) },
                    )

                    val collectJob = launch(streamWorker) {
                        try {
                            agyHubClient.streamAgentStateUpdates(conversationId, hubUrl).collect { resp ->
                                if (activeStreamConversationId != conversationId) {
                                    Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel Stream] Dropping frame for inactive conversation (active=$activeStreamConversationId vs frame=$conversationId)")
                                    return@collect
                                }

                                lastFrameAtMs.set(android.os.SystemClock.elapsedRealtime())
                                backoffMs = 1_000L
                                cloudInitial404Retries = 0

                                val update = resp.update
                                val statusStr = update?.status?.name ?: ""
                                val stepsCount = update?.main_trajectory_update?.steps_update?.steps?.size ?: 0
                                Log.d("CHAT_OPEN_DEBUG", "📥 [ChatViewModel Stream Frame] convId=$conversationId, isFirstChunk=$isFirstChunk, status=$statusStr, stepsCount=$stepsCount")
                                val historyChunk = isFirstChunk
                                isFirstChunk = false
                                if (historyChunk) pendingHistoryChunk = true
                                val turns = if (update != null) trajectoryEngine.ingestAgentStateUpdate(update) else trajectoryEngine.getTurns()
                                if (historyChunk && !historyBackfillAttempted && trajectoryEngine.missingHistoryPrefixCount() > 0) {
                                    historyBackfillAttempted = true
                                    launch(streamWorker) {
                                        val steps = runCatching {
                                            agyHubClient.getCascadeTrajectorySteps(conversationId, hubUrl).getOrNull()
                                        }.getOrNull()
                                        if (!steps.isNullOrEmpty() && activeStreamConversationId == conversationId) {
                                            latestTurns = trajectoryEngine.ingestBackfilledHistory(steps)
                                            frameRevision++
                                            pendingHistoryChunk = true
                                            messagePublisher.cancel()
                                            publishState(forceSlowLane = true)
                                        }
                                    }
                                }
                                latestTurns = turns
                                frameRevision++
                                hasUnpublishedFrame = true

                                val isRunning = trajectoryEngine.isRunning
                                val isWaiting = trajectoryEngine.isWaitingInteraction
                                val fullyIdle = trajectoryEngine.fullyIdle
                                // Reserve immediate flush strictly for true terminal/interactive boundaries;
                                // route non-terminal isRunning/isWaiting oscillations through the 33ms coalescer.
                                val enteringIdle = fullyIdle && lastPublishedFullyIdle != true
                                val enteringTerminal = !isRunning && lastPublishedRunning == true
                                val enteringInteraction = isWaiting && lastPublishedWaiting != true
                                val immediateFlush = historyChunk ||
                                    enteringIdle ||
                                    enteringTerminal ||
                                    enteringInteraction

                                if (immediateFlush) {
                                    messagePublisher.cancel()
                                    publishState(forceSlowLane = true)
                                } else {
                                    messagePublisher.schedule()
                                }
                            }
                            if (hasUnpublishedFrame && activeStreamConversationId == conversationId) {
                                messagePublisher.cancel()
                                publishState(forceSlowLane = true)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            streamFailure = e
                        } finally {
                            messagePublisher.cancel()
                        }
                    }

                    val watchdogJob = launch(Dispatchers.Default) {
                        var mismatchSinceMs = 0L
                        while (isActive && collectJob.isActive && activeStreamConversationId == conversationId) {
                            delay(1_000L)
                            val now = android.os.SystemClock.elapsedRealtime()
                            val streamRunning = _streamRun.value?.let { it.conversationId == conversationId && it.loopRunning } == true
                            val optimisticActive = _optimisticSend.value?.conversationId == conversationId
                            val summaryConv = _conversations.value.find { it.id == conversationId }
                            val summaryIdle = summaryConv != null && !summaryConv.isRunning
                            val silentMs = now - lastFrameAtMs.get()
                            val waitingInteraction = trajectoryEngine.conversationId == conversationId && trajectoryEngine.isWaitingInteraction
                            if (streamRunning && !optimisticActive && summaryIdle && silentMs >= 5_000L) {
                                if (mismatchSinceMs == 0L) mismatchSinceMs = now
                                if (now - mismatchSinceMs >= 4_000L && now - lastRehydrateAtMs >= 10_000L) {
                                    Log.w("CHAT_OPEN_DEBUG", "🔄 [ChatViewModel Stream Watchdog] Stream RUNNING while summary IDLE and silent for ${silentMs}ms (convId=$conversationId); rehydrating")
                                    lastRehydrateAtMs = now
                                    rehydrateRequested = true
                                    collectJob.cancel()
                                    break
                                }
                            } else {
                                mismatchSinceMs = 0L
                                if (streamRunning && !waitingInteraction && silentMs >= 20_000L && now - lastRehydrateAtMs >= 25_000L) {
                                    Log.w("CHAT_OPEN_DEBUG", "🔄 [ChatViewModel Stream Watchdog] Stream RUNNING with no frames for ${silentMs}ms (convId=$conversationId); rehydrating")
                                    lastRehydrateAtMs = now
                                    rehydrateRequested = true
                                    collectJob.cancel()
                                    break
                                }
                            }
                        }
                    }

                    collectJob.join()
                    watchdogJob.cancel()
                }

                if (rehydrateRequested && activeStreamConversationId == conversationId) {
                    isFirstChunk = true
                    continue
                }
                streamFailure?.let { throw it }

                if (isFirstChunk) {
                    if (activeStreamConversationId != conversationId) break
                    val isHubOnline = agyBridgeService.hubStatus.value.status == "online"
                    Log.w("CHAT_OPEN_DEBUG", "⚠️ [ChatViewModel Stream Loop] Stream finished without delivering frames: isFirstChunk=true, isHubOnline=$isHubOnline; reconnecting in ${backoffMs}ms")
                    withContext(Dispatchers.Main) {
                        if (activeStreamConversationId != conversationId) return@withContext
                        _isLoadingConversation.value = false
                        _isReconnecting.value = true
                        val isKnownExisting = _conversations.value.any { it.id == conversationId && it.title != "New Chat" }
                        if (isKnownExisting && _messages.value.isEmpty()) {
                            _conversationError.value = "未收到 Antigravity 的任何消息，正在重连…"
                            _isServerOnline.value = isHubOnline
                        } else {
                            _conversationError.value = null
                        }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                    continue
                } else {
                    // Transient EOF after receiving data: preserve active turn state and reconnect with capped backoff.
                    Log.w("CHAT_OPEN_DEBUG", "🔄 [ChatViewModel Stream Loop] Stream EOF for $conversationId; reconnecting in ${backoffMs}ms")
                    withContext(Dispatchers.Main) {
                        if (activeStreamConversationId == conversationId) {
                            _isReconnecting.value = true
                        }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                    isFirstChunk = true
                    continue
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    break
                }
                Log.e("CHAT_OPEN_DEBUG", "❌ [ChatViewModel Stream Exception] convId=$conversationId: ${e.message}", e)
                Log.w("ChatViewModel", "Persistent stream error ($conversationId): ${e.message}; reconnecting in ${backoffMs}ms")
                val rawErr = e.localizedMessage ?: e.message ?: e.toString()
                if (isCloudConv && isFirstChunk && isTransientNotFoundError(rawErr) &&
                    cloudInitial404Retries < CLOUD_INITIAL_404_RETRY_DELAYS_MS.size) {
                    val retryDelayMs = CLOUD_INITIAL_404_RETRY_DELAYS_MS[cloudInitial404Retries++]
                    Log.w("CHAT_OPEN_DEBUG", "🔄 [ChatViewModel Stream] Transient cloud initial 404 ($conversationId) attempt=$cloudInitial404Retries; retrying in ${retryDelayMs}ms")
                    withContext(Dispatchers.Main) {
                        if (activeStreamConversationId == conversationId) _isReconnecting.value = true
                    }
                    delay(retryDelayMs)
                    continue
                }
                val helpfulMsg = if (rawErr.contains("Connect", ignoreCase = true) || rawErr.contains("Failed to connect", ignoreCase = true)) {
                    application.getString(R.string.onboarding_chat_agy_stream_connect_failed)
                } else {
                    application.getString(R.string.onboarding_chat_agy_stream_load_failed)
                }

                withContext(Dispatchers.Main) {
                    if (activeStreamConversationId != conversationId) return@withContext
                    _isServerOnline.value = false
                    _isReconnecting.value = true
                    _isLoadingConversation.value = false
                    if (_messages.value.isEmpty()) {
                        _conversationError.value = helpfulMsg
                    }
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                isFirstChunk = true
            }
        }
        // no live stream for this chat any more: its sidebar summary decides again
        _streamRun.compareAndSet(_streamRun.value?.takeIf { it.conversationId == conversationId }, null)
    }
}

internal fun AgyChatBackend.clearOptimisticSend() {
    optimisticTimeoutJob?.cancel()
    optimisticTimeoutJob = null
    _optimisticSend.value = null
}

internal fun AgyChatBackend.startOptimisticSend(conversationId: String, tag: String) {
    optimisticTimeoutJob?.cancel()
    _optimisticSend.value = OptimisticSend(conversationId, tag)
    // safety net only: the stream normally confirms within a moment
    optimisticTimeoutJob = backendScope.launch {
        delay(30_000)
        if (_optimisticSend.value?.tag == tag) _optimisticSend.value = null
    }
}

/** The open chat's queue: the daemon's queued messages plus sends from this app it does not list yet. */
internal fun AgyChatBackend.refreshQueuedMessages(conversationId: String) {
    if (_currentConversation.value?.id != conversationId) return
    val server = if (trajectoryEngine.conversationId == conversationId) trajectoryEngine.queuedMessages() else emptyList()
    val origin = conversationQueueOrigin(conversationId)
    val serverTags = server.flatMap { it.tags }.toSet()
    val local = localQueued[conversationId]
    val pending = if (local == null) emptyList() else synchronized(local) {
        // listed by the daemon now (or already delivered): no longer pending here
        local.keys.removeAll { it in serverTags || trajectoryEngine.hasSeenClientTag(it) }
        local.values.toList()
    }
    _queuedMessages.value = server.map { e ->
        val key = QueueKey(origin, conversationId, e.id)
        val operating = key in queueActions
        ai.antigem.domain.model.QueuedMessage(
            id = e.id,
            text = e.text,
            attachmentCount = e.media.size,
            canSendNow = !operating && key !in promotedOrUncertain &&
                e.deliveryStrategy == exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE,
            canDelete = !operating,
            isPending = operating
        )
    } + pending
}

internal suspend fun AgyChatBackend.executeStream(
    conv: Conversation,
    currentHistory: List<ChatMessage>,
    isRetryAfterRefresh: Boolean = false,
    existingAssistantMsgId: String? = null,
    existingToolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
    priorTextPrefix: String = "",
    mediaItems: List<ai.antigem.data.remote.AgyHubClient.AgyMediaItem> = emptyList(),
    // the text to send; null = the last user message of [currentHistory]
    promptText: String? = null,
    // queued for after the current work: no reply placeholder, it shows in the queued-messages card
    queued: Boolean = false,
    clientMessageId: String? = null,
    onAccepted: ((String) -> Unit)? = null,
    pinnedOperation: AgyHubPinnedOperation? = null,
    compactScope: ai.antigem.data.remote.SlashCommandsCache.Scope? = null,
    onNotSent: ((String) -> Unit)? = null
) {
    val pinned = try {
        pinnedOperation ?: AgyHubPinnedOperation.capture(targetRuntime(conv))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (_currentConversation.value?.id == conv.id) _conversationError.value = failure.message
        onNotSent?.invoke(conv.id)
        return
    }
    _bridgeStatusMessage.value = null

    val assistantMsgId = if (queued) (currentAssistantMsgId ?: "") else existingAssistantMsgId ?: UUID.randomUUID().toString()
    if (!queued) currentAssistantMsgId = assistantMsgId
    val clientTag = clientMessageId?.let { ai.antigem.data.remote.services.AgyChatService.clientMsgTag(it) }

    // a queued message that could not be sent: out of the queue card, and say so
    suspend fun failQueued(err: String) = withContext(Dispatchers.Main) {
        localQueued[conv.id]?.let { synchronized(it) { it.remove(clientTag) } }
        refreshQueuedMessages(conv.id)
        ai.antigem.data.remote.DataUiBridge.showToast(application.getString(R.string.native_agy_toast_queue_failed, err), true, false)
    }

    if (queued) {
        // nothing to show in the chat yet
    } else if (existingAssistantMsgId == null) {
        val hasStreamingAssistant = _messages.value.any { it.role == MessageRole.ASSISTANT && it.isStreaming }
        if (!hasStreamingAssistant) {
            val assistantMsg = ChatMessage(
                id = assistantMsgId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = priorTextPrefix,
                toolCalls = existingToolCalls,
                isStreaming = true
            )
            _messages.value = _messages.value + assistantMsg
        }
    } else {
        updateAssistantMessage(
            msgId = assistantMsgId,
            content = priorTextPrefix,
            thought = "",
            thoughtDuration = null,
            toolCalls = existingToolCalls,
            isStreaming = true,
            forceImmediate = true
        )
    }

    val hubUrl = AuthPreferences.currentHubUrl
    val userPrompt = promptText ?: currentHistory.lastOrNull { it.role == MessageRole.USER }?.content ?: ""
    val deliveryStrategy = if (queued) exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE
        else exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION
    val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(conv.modelId)

    val convWorkspace = conv.workspaceUri

    val isKnownOnDaemon = knownDaemonCascadeIds.contains(conv.id) ||
            (conv.id !in unstartedCascadeIds && conv.stepCount > 0)

    backendScope.launch(Dispatchers.IO + pinned) {
        var deliveryAttempted = false
        try {
            pinned.verify()
            if (compactScope != null) check(isKnownOnDaemon && !queued && compactScope.cascadeId == conv.id)
            checkCascadeOwner(conv, newAllowed = !isKnownOnDaemon && conv.id in unstartedCascadeIds && pinnedOperation != null, runtimeId = pinned.runtimeId)
            val workspaceUri = if (isKnownOnDaemon || convWorkspace.isBlank() || conv.isCloud) "" else {
                val path = convWorkspace.removePrefix("file://")
                val runtime = pinned.runtimeId?.let {
                    ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
                }
                val mapped = if (runtime == null) path else
                    ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, runtime, path)
                "file://$mapped"
            }
            // If brand new conversation not yet on daemon, call startCascade FIRST and await it!
            if (!isKnownOnDaemon) {
                val startRes = agyHubClient.startCascade(
                    cascadeId = conv.id,
                    modelEnum = modelEnum,
                    workspaceUri = workspaceUri,
                    hubUrl = hubUrl,
                    cloudProjectId = conv.cloudProjectId
                )
                // already on the hub (e.g. a voice call started it): nothing to start, carry on and send
                if (startRes.isFailure && !isAlreadyOnHub(startRes.exceptionOrNull()?.message)) {
                    val rawErr = startRes.exceptionOrNull()?.message ?: "Failed to start conversation on daemon"
                    val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                    Log.e("ChatViewModel", "startCascade error: $rawErr")
                    // No prompt RPC has been made, even if cascade creation itself is uncertain.
                    onNotSent?.invoke(conv.id)
                    val isAuth = err.contains("auth", ignoreCase = true) || rawErr.contains("auth", ignoreCase = true)
                    val formattedErr = ChatErrorPresentation(
                        title = when {
                            conv.isCloud -> application.getString(R.string.onboarding_chat_agy_cloud_start_failed_title)
                            isAuth -> application.getString(R.string.onboarding_chat_agy_auth_required_title)
                            else -> application.getString(R.string.onboarding_chat_agy_start_conv_failed_title)
                        },
                        userMessage = when {
                            conv.isCloud -> err
                            isAuth -> application.getString(R.string.onboarding_chat_agy_auth_required_detail)
                            else -> application.getString(R.string.onboarding_chat_agy_start_conv_failed_detail)
                        },
                        shortError = err,
                        fullError = rawErr
                    ).marker()
                    if (queued) {
                        failQueued(err)
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        clearOptimisticSend()
                        isPromptInFlight = false
                        _isStreaming.value = false
                        hasSeenTurnActivity = false
                        trajectoryEngine.cancelRunning()
                        updateAssistantMessage(
                            msgId = assistantMsgId,
                            content = formattedErr,
                            isStreaming = false,
                            forceImmediate = true
                        )
                    }
                    return@launch
                }
                if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                    pinned.verify()
                    check(rememberCascadeOwner(conv.id, pinned.runtimeId)) { "无法确认新 AGY 会话所属环境。" }
                }
                knownDaemonCascadeIds.add(conv.id)
                unstartedCascadeIds.remove(conv.id)
                if (workspaceUri.isNotBlank()) {
                    val projName = java.io.File(workspaceUri.removePrefix("file://")).name
                    agyHubClient.updateProjectSettings(
                        projectId = "default-cli-project",
                        projectName = projName,
                        folderUris = listOf(workspaceUri),
                        hubUrl = hubUrl
                    )
                }
                val updatedWithWs = conv.copy(workspaceUri = ai.antigem.data.agent.appWorkspaceUri(application, workspaceUri))
                withContext(Dispatchers.Main) {
                    _currentConversation.value = updatedWithWs
                    _conversations.value = _conversations.value.map { if (it.id == updatedWithWs.id) updatedWithWs else it }
                }
            }

            // Ensure persistent stream is active for this conversation
            if (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true) {
                startPersistentStream(conv.id)
            }

            // Reset turn boundary and state for this active turn (a queued message does not start one now)
            if (!queued) {
                currentTurnStartStep = totalStepsCount
                hasStartedRunning = false
                hasSeenTurnActivity = false
            }

            val currentAutoExecPolicy = securityManager.commandPolicy(conv)

            // project checkpoint (when on): the files right before Antigravity gets the message (local projects
            // only: a cloud chat's files are not on the bridge's machine). A queued one never holds anything up.
            if (compactScope == null && clientMessageId != null && !conv.isCloud) {
                val ws = _currentConversation.value?.takeIf { it.id == conv.id }?.workspaceUri?.takeIf { it.isNotBlank() } ?: conv.workspaceUri
                val title = promptText ?: userPrompt
                val checkpointRuntime = if (AuthPreferences.isRemoteEndpoint()) null else nativeRuntimeId(conv.id)
                if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
                    val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
                    if (queued) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.AGY, conv.id, ws, clientMessageId, title, storage = storage)
                    else ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.AGY, conv.id, ws, clientMessageId, title, storage = storage)
                }
            }

            if (compactScope == null && !conv.isCloud) {
                val teamConv = _currentConversation.value?.takeIf { it.id == conv.id } ?: conv
                localTeam.ensureRoot(teamConv, pinned, hubUrl)
            }

            deliveryAttempted = true
            var sendRes = agyHubClient.sendUserPrompt(
                cascadeId = conv.id,
                text = userPrompt,
                modelEnum = modelEnum,
                autoExecutionPolicy = currentAutoExecPolicy,
                media = mediaItems,
                hubUrl = hubUrl,
                deliveryStrategy = deliveryStrategy,
                clientMessageId = clientMessageId,
                cloud = conv.isCloud,
                compactScope = compactScope,
                planningMode = securityManager.effectivePlanningMode(),
            )

            if (sendRes.isFailure) {
                val err = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                Log.e("ChatViewModel", "sendUserPrompt error: $err")
                // If trajectory was not found on daemon (e.g. daemon restarted or session expired),
                // attempt to re-start cascade and retry sending the prompt once!
                // Never recreate a lost local trajectory automatically: it may
                // belong to another HOME or service generation.
                if (compactScope == null && !ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                    (err.contains("trajectory not found", ignoreCase = true) || err.contains("not found", ignoreCase = true))) {
                    Log.i("ChatViewModel", "Trajectory not found on daemon. Attempting to restart cascade ${conv.id} and retry...")
                    val restartRes = agyHubClient.startCascade(
                        cascadeId = conv.id,
                        modelEnum = modelEnum,
                        workspaceUri = workspaceUri,
                        hubUrl = hubUrl,
                        cloudProjectId = conv.cloudProjectId
                    )
                    if (restartRes.isSuccess) {
                        knownDaemonCascadeIds.add(conv.id)
                        sendRes = agyHubClient.sendUserPrompt(
                            cascadeId = conv.id,
                            text = userPrompt,
                            modelEnum = modelEnum,
                            autoExecutionPolicy = currentAutoExecPolicy,
                            media = mediaItems,
                            hubUrl = hubUrl,
                            deliveryStrategy = deliveryStrategy,
                            clientMessageId = clientMessageId,
                            cloud = conv.isCloud,
                            planningMode = securityManager.effectivePlanningMode(),
                        )
                    }
                }
            }

            if (sendRes.isSuccess) {
                if (!queued) onAccepted?.invoke(conv.id)
                isPromptInFlight = false
            } else if (queued) {
                failQueued(sendRes.exceptionOrNull()?.message ?: "Failed to send message")
            } else {
                val rawErr = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                // a cloud chat: Google's limits (busy, daily VM time, chat limits) in plain words
                val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                Log.e("ChatViewModel", "sendUserPrompt final error: $rawErr")
                val isAuthErr = err.contains("auth", ignoreCase = true) || rawErr.contains("auth", ignoreCase = true)
                val isQuotaErr = err.contains("quota", ignoreCase = true) || err.contains("credit", ignoreCase = true) || err.contains("429")
                val isModelErr = err.contains("model not found", ignoreCase = true)
                val isConnErr = err.contains("connect", ignoreCase = true) || err.contains("network", ignoreCase = true)
                val formattedErr = ChatErrorPresentation(
                    title = when {
                        conv.isCloud -> application.getString(R.string.onboarding_chat_agy_cloud_agent_title)
                        isAuthErr -> application.getString(R.string.onboarding_chat_agy_auth_required_title)
                        isQuotaErr -> application.getString(R.string.onboarding_chat_agy_quota_exceeded_title)
                        isModelErr -> application.getString(R.string.onboarding_chat_agy_model_not_found_title)
                        isConnErr -> application.getString(R.string.onboarding_chat_agy_server_conn_error_title)
                        else -> application.getString(R.string.onboarding_chat_agy_delivery_error_title)
                    },
                    userMessage = when {
                        conv.isCloud -> err
                        isAuthErr -> application.getString(R.string.onboarding_chat_agy_auth_required_detail)
                        isQuotaErr -> application.getString(R.string.onboarding_chat_agy_quota_exceeded_detail)
                        isModelErr -> application.getString(R.string.onboarding_chat_agy_model_not_found_detail)
                        isConnErr -> application.getString(R.string.onboarding_chat_agy_server_conn_error_detail)
                        else -> application.getString(R.string.onboarding_chat_agy_delivery_error_detail)
                    },
                    shortError = err,
                    fullError = rawErr
                ).marker()
                withContext(Dispatchers.Main) {
                    clearOptimisticSend()
                    _isServerOnline.value = false
                    isPromptInFlight = false
                    _isStreaming.value = false
                    hasSeenTurnActivity = false
                    trajectoryEngine.cancelRunning()
                    updateAssistantMessage(
                        msgId = assistantMsgId,
                        content = formattedErr,
                        isStreaming = false,
                        forceImmediate = true
                    )
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (!deliveryAttempted) onNotSent?.invoke(conv.id)
            Log.e("ChatViewModel", "sendUserPrompt exception: ${e.message}", e)
            if (queued) {
                failQueued(e.message ?: "未知错误")
                return@launch
            }
            val errorMessage = e.message ?: "未知错误"
            val formattedErr = ChatErrorPresentation(
                title = application.getString(R.string.onboarding_chat_agy_execution_failed_title),
                userMessage = application.getString(R.string.onboarding_chat_agy_execution_failed_detail),
                shortError = errorMessage,
                fullError = e.stackTraceToString()
            ).marker()
            withContext(Dispatchers.Main) {
                clearOptimisticSend()
                _isServerOnline.value = false
                isPromptInFlight = false
                _isStreaming.value = false
                hasSeenTurnActivity = false
                trajectoryEngine.cancelRunning()
                updateAssistantMessage(
                    msgId = assistantMsgId,
                    content = formattedErr,
                    isStreaming = false,
                    forceImmediate = true
                )
            }
        }
    }
}

internal fun AgyChatBackend.updateAssistantMessage(
    msgId: String,
    content: String,
    thought: String? = null,
    thoughtDuration: Long? = null,
    toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
    isStreaming: Boolean,
    tokenUsage: ai.antigem.domain.model.TokenUsage? = null,
    rawPayload: String? = null,
    forceImmediate: Boolean = false
) {
    val now = System.currentTimeMillis()
    if (!forceImmediate && isStreaming && (now - lastStreamUpdateTime < 30)) {
        return
    }
    lastStreamUpdateTime = now
    // Auto-extract chat title if present
    if (content.contains("<chat_title>", ignoreCase = true)) {
        val titleMatch = Regex("<chat_title>([\\s\\S]*?)</chat_title>", RegexOption.IGNORE_CASE).find(content)
        if (titleMatch != null) {
            val extractedTitle = titleMatch.groupValues[1].trim().replace("\"", "").replace("'", "")
            val conv = _currentConversation.value
            if (conv != null && extractedTitle.isNotBlank() && conv.title != extractedTitle) {
                val updated = conv.copy(title = extractedTitle)
                _currentConversation.value = updated
                _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
            }
        }
    }

    val list = _messages.value.toMutableList()
    val index = list.indexOfFirst { it.id == msgId }
    if (index >= 0) {
        val existing = list[index]
        val finalToolCalls = if (toolCalls.isNotEmpty()) toolCalls else existing.toolCalls
        list[index] = existing.copy(
            content = content,
            thoughtText = thought?.ifEmpty { null } ?: existing.thoughtText,
            thoughtDurationMs = thoughtDuration ?: existing.thoughtDurationMs,
            toolCalls = finalToolCalls,
            isStreaming = isStreaming,
            tokenUsage = tokenUsage ?: existing.tokenUsage,
            rawPayload = rawPayload ?: existing.rawPayload
        )
        _messages.value = list
        android.util.Log.d("PERF_TRACE", "🌊 [Streaming Emit] ID=${msgId.take(8)}, len=${content.length}, isStreaming=$isStreaming")
    } else {
        val conv = _currentConversation.value
        if (conv != null) {
            val newMsg = ChatMessage(
                id = msgId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = content,
                toolCalls = toolCalls,
                isStreaming = isStreaming
            )
            list.add(newMsg)
            _messages.value = list
        }
    }
}

internal fun AgyChatBackend.stopStreamingImpl() {
    val conv = _currentConversation.value ?: return
    val pinned = pinCascadeAction(conv.id) ?: return
    val origin = conversationQueueOrigin(conv.id)
    backendScope.launch(pinned) {
        val result = agyHubClient.cancelCascadeInvocation(conv.id, origin.hub)
        if (result.isFailure) {
            uiHooks.onErrorMessage("无法确认 AGY 已取消任务：${result.exceptionOrNull()?.message ?: "原生服务未确认"}")
            return@launch
        }
        // A supplement still waiting for its native echo will not be delivered into a canceled turn.
        dropPendingSupplements(conv.id)
        if (_optimisticSend.value?.conversationId == conv.id) clearOptimisticSend()
        // A confirmed cancel settles the foreground turn now; background work remains visible
        // through the native frames that keep arriving on the persistent stream.
        trajectoryEngine.cancelRunning()
        _isStreaming.value = false
        if (activeStreamConversationId == conv.id) {
            _streamRun.value = StreamRunState(
                conv.id,
                loopRunning = false,
                fullyIdle = _streamRun.value?.takeIf { it.conversationId == conv.id }?.fullyIdle ?: true,
            )
        }
        // RPC success acknowledges cancellation, not termination of all work.
        // Keep receiving native trajectory state, including final tool updates.
        if (_currentConversation.value?.id == conv.id && conversationQueueOrigin(conv.id) == origin &&
            (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true)) {
            startPersistentStream(conv.id)
        }
    }
}
