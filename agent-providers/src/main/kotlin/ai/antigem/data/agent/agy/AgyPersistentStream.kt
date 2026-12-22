package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.SessionUsageAccumulator
import ai.antigem.data.remote.ConfirmedProjectionBridgeClient
import ai.antigem.data.remote.UsageLedgerBridgeClient
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.chat.ingestBackfilledHistory
import ai.antigem.domain.chat.missingHistoryPrefixCount
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.domain.model.ChatTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.util.Log
import ai.antigem.domain.model.AgentKind

private data class ConfirmedAgyProjection(
    val sourceRevision: Long,
    val snapshot: ConfirmedProjectionBridgeClient.Snapshot,
)

private val CLOUD_INITIAL_404_RETRY_DELAYS_MS = longArrayOf(150L, 300L, 500L, 750L, 1_000L)

private fun isTransientNotFoundError(rawErr: String): Boolean =
    rawErr.contains("404") ||
        rawErr.contains("NOT_FOUND", ignoreCase = true) ||
        rawErr.contains("not found", ignoreCase = true)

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

    val streamOrigin = conversationQueueOrigin(conversationId)
    val usageScope = UsageLedgerBridgeClient.storageScope()
    val projectionScope = ConfirmedProjectionBridgeClient.localScope()
    val streamWorker = Dispatchers.IO.limitedParallelism(1)
    persistentStreamJob = backendScope.launch(streamWorker) {
        val hubUrl = AuthPreferences.currentHubUrl
        var isFirstChunk = true
        val lastFrameAtMs = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
        var lastRehydrateAtMs = 0L
        var lastMirroredUsage: SessionUsageSummary? = null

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
                    val projectionUpdates = projectionScope?.let { target ->
                        Channel<ConfirmedAgyProjection>(Channel.CONFLATED).also { updates ->
                            launch(Dispatchers.IO) {
                                for (update in updates) {
                                    if (activeStreamConversationId != conversationId ||
                                        conversationQueueOrigin(conversationId) != streamOrigin
                                    ) break
                                    try {
                                        ConfirmedProjectionBridgeClient.publish(
                                            target, "agy", conversationId, update.sourceRevision, update.snapshot,
                                        )
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        Log.d("AgyProjection", "Confirmed projection unavailable", failure)
                                    }
                                }
                            }.invokeOnCompletion { updates.cancel() }
                        }
                    }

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
                        val settled = !isRunning && (fullyIdle || lastPublishedRunning == true)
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

                        if (runSlowLane && projectionUpdates != null &&
                            activeStreamConversationId == conversationId && trajectoryEngine.conversationId == conversationId
                        ) {
                            projectionUpdates.trySend(ConfirmedAgyProjection(
                                android.os.SystemClock.elapsedRealtimeNanos(),
                                ConfirmedProjectionBridgeClient.Snapshot(
                                    msgs, trajectoryEngine.runState.value, trajectoryEngine.contextState.value,
                                    trajectoryEngine.sessionUsage.value,
                                ),
                            ))
                        }

                        if (settled && activeStreamConversationId == conversationId &&
                            trajectoryEngine.missingHistoryPrefixCount() == 0
                        ) {
                            val usage = trajectoryEngine.sessionUsage.value
                            if (usage.conversationId == conversationId && usage.source == MetricSource.EXACT && usage.hasAnyData &&
                                usage != lastMirroredUsage && conversationQueueOrigin(conversationId) == streamOrigin &&
                                SessionUsageAccumulator.mirrorSummary(usage, costOnlyIsData = true, scope = usageScope)
                            ) {
                                lastMirroredUsage = usage
                            }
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
                    }.also { job -> job.invokeOnCompletion { projectionUpdates?.close() } }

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
