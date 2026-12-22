package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MessageRole
import java.io.File
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG

// Session following, transcript publishing, historical image hydration, telemetry, and official token-based turn cost estimation.

internal fun DshBackendService.refreshRunState(sessionId: String?) {
    val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
    val transcript = activeTranscript?.takeIf { it.conversationId == sid }
    val compactingCommand = localCompactingSessionId == sid
    _runState.value = if (transcript != null) {
        transcript.runSnapshot(
            hasPendingApproval = false,
            hasPendingQuestion = false,
            isCompactingOverride = compactingCommand
        ).let { snapshot ->
            val pending = pendingOptimisticMessage?.takeIf {
                it.sessionId == sid && System.currentTimeMillis() - it.message.createdAt < OPTIMISTIC_MESSAGE_TIMEOUT_MS
            }
            if (snapshot.phase == AgentRunPhase.IDLE && pending != null)
                snapshot.copy(phase = AgentRunPhase.WAITING_MODEL, startedAtMs = pending.message.createdAt)
            else snapshot
        }
    } else {
        val phase = when {
            compactingCommand -> AgentRunPhase.COMPACTING
            _isStreaming.value -> AgentRunPhase.WAITING_MODEL
            else -> AgentRunPhase.IDLE
        }
        AgentRunSnapshot(
            conversationId = sid,
            agent = AgentKind.DSH,
            phase = phase,
            updatedAtMs = System.currentTimeMillis(),
        )
    }
}

internal fun DshBackendService.startFollowingSession(sessionId: String) {
    followJob?.cancel()
    val sessionCwd = _currentConversation.value?.workingDirectory
        ?: _conversations.value.firstOrNull { it.id == sessionId }?.workingDirectory
    val transcript = DshTranscript(
        conversationId = sessionId,
        sessionCwd = sessionCwd,
        resolveCachedImagePath = { attId -> resolveHydratedImagePath(sessionId, attId) }
    )
    transcript.liveFailures = runtimeFailures
    activeTranscript = transcript
    val opt = pendingOptimisticMessage
    val handoff = _currentConversation.value?.firstPromptHandoff?.takeIf { it.conversationId == sessionId }
    if (opt != null && (opt.sessionId == sessionId ||
            (handoff != null && opt.sessionId == handoff.draftId && opt.message.renderClientId == handoff.clientId))
    ) {
        val rebound = opt.copy(
            sessionId = sessionId,
            message = opt.message.copy(conversationId = sessionId)
        )
        pendingOptimisticMessage = rebound
        _messages.value = listOf(rebound.message)
    } else {
        pendingOptimisticMessage = null
        _messages.value = emptyList()
    }
    _queuedMessages.value = emptyList()
    _sessionControls.value = null
    localCompactingSessionId = null
    _actionCards.value = emptyList()
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY

    lastFollowRunning = false
    followJob = scope.launch(transcriptWorker) {
        // Give a new follow its own preview queue so old synchronous reads cannot block its first image.
        val imageReads = Semaphore(4)
        val hydrateImages: (List<DshHistoryImage>) -> Unit = { refs ->
            hydrateHistoricalImages(sessionId, refs, transcript, this, imageReads)
        }
        launch { observeDshSessionControls(sessionId, transcript) }
        val streamPublisher = AgentCoalescingTask(
            scope = this,
            context = transcriptWorker,
            intervalMs = 40L
        ) {
            publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = false, hydrateImages = hydrateImages)
        }
        val heavyMetadataPublisher = AgentCoalescingTask(
            scope = this,
            context = transcriptWorker,
            intervalMs = 200L
        ) {
            publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = true, hydrateImages = hydrateImages)
        }
        val immediateHeavyEventTypes = setOf(
            "turn/end",
            "turn/error",
            "session/error",
            "action-cards/decision",
            "permission/preset",
            "approval/policy",
            "plan/mode",
            "plan-mode/entered",
            "plan/enter",
        )
        var reconnectBackoffMs = 500L
        try {
            while (true) {
                val client = rpc ?: break
                val linkRuntimeId = fileLinkRuntimeId(client)
                var receivedFrame = false
                try {
                    val handle = client.openSessionFollow(sessionId)
                    handle.asFlow().collect { frame ->
                        if (activeTranscript !== transcript || rpc !== client || _currentConversation.value?.id != sessionId) return@collect
                        receivedFrame = true
                        reconnectBackoffMs = 500L
                        val frameObj = frame as? JsonObject
                        val frameType = frameObj
                            ?.get("type")
                            ?.let { (it as? JsonPrimitive)?.contentOrNull }
                        val nestedEventType = if (frameType == "event") {
                            ((frameObj?.get("event") as? JsonObject) ?: frameObj)
                                ?.get("type")
                                ?.let { (it as? JsonPrimitive)?.contentOrNull }
                        } else {
                            null
                        }
                        val wasRunning = transcript.isRunning
                        transcript.applyLocalFollowFrame(frame, linkRuntimeId, client)
                        val becameIdle = wasRunning && !transcript.isRunning
                        val isImmediateHeavy = frameType == "snapshot" ||
                            becameIdle ||
                            (nestedEventType != null && nestedEventType in immediateHeavyEventTypes)
                        when {
                            frameType == "assistant-stream" -> streamPublisher.schedule()
                            isImmediateHeavy -> {
                                streamPublisher.cancel()
                                heavyMetadataPublisher.cancel()
                                publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = true, hydrateImages = hydrateImages)
                            }
                            else -> {
                                streamPublisher.schedule()
                                heavyMetadataPublisher.schedule()
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w(TAG, "session/follow interrupted for $sessionId: ${e.message}")
                    val pending = pendingOptimisticMessage
                    if (pending != null &&
                        (pending.sessionId.isBlank() || pending.sessionId == sessionId) &&
                        System.currentTimeMillis() - pending.message.createdAt >= OPTIMISTIC_MESSAGE_TIMEOUT_MS
                    ) {
                        pending.message.renderClientId?.let(::clearOptimisticUserMessageImpl)
                    }
                }
                streamPublisher.cancel()
                heavyMetadataPublisher.cancel()
                delay(reconnectBackoffMs)
                reconnectBackoffMs = if (receivedFrame) 500L else (reconnectBackoffMs * 2).coerceAtMost(8_000L)
            }
        } finally {
            streamPublisher.cancel()
            heavyMetadataPublisher.cancel()
        }
    }
}

internal fun DshBackendService.bindPendingLocalSentImages(sessionId: String, transcript: DshTranscript): Boolean {
    val queue = pendingLocalSentImages[sessionId] ?: return false
    if (synchronized(queue) { queue.isEmpty() }) return false
    val missing = transcript.missingImageRefs()
    if (missing.isEmpty()) return false
    val batch = synchronized(queue) {
        if (queue.isEmpty()) null else queue.removeFirst()
    } ?: return false
    val targetRefs = missing.takeLast(batch.size)
    val count = minOf(targetRefs.size, batch.size)
    if (count == 0) return false
    val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
    dir.mkdirs()
    var boundAny = false
    for (i in 0 until count) {
        val ref = targetRefs[i]
        val sent = batch[i]
        val bytes = runCatching {
            android.util.Base64.decode(sent.base64Data, android.util.Base64.DEFAULT)
        }.getOrNull() ?: continue
        val ext = when ((ref.mediaType ?: sent.mediaType).lowercase()) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "png"
        }
        val safeId = ref.attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outFile = File(dir, "$safeId.$ext")
        runCatching {
            outFile.writeBytes(bytes)
            hydratedImagePaths["$sessionId:${ref.attachmentId}"] = outFile.absolutePath
            boundAny = true
        }
    }
    return boundAny
}

internal fun DshBackendService.publishFollowTranscript(
    sessionId: String,
    transcript: DshTranscript,
    includeHeavyMetadata: Boolean,
    hydrateImages: (List<DshHistoryImage>) -> Unit,
) {
    if (activeTranscript !== transcript || _currentConversation.value?.id != sessionId) return
    bindPendingLocalSentImages(sessionId, transcript)
    val enrichedMsgs = pricedTranscriptMessages(transcript)
    val pendingOpt = pendingOptimisticMessage?.let { pending ->
        if (System.currentTimeMillis() - pending.message.createdAt >= OPTIMISTIC_MESSAGE_TIMEOUT_MS) {
            pendingOptimisticMessage = null
            null
        } else {
            pending
        }
    }
    val msgs = if (pendingOpt != null && (pendingOpt.sessionId.isBlank() || pendingOpt.sessionId == sessionId)) {
        val newUsers = enrichedMsgs.asSequence().filter { it.role == MessageRole.USER }.drop(pendingOpt.baseUserCount)
        val pendingClientId = pendingOpt.message.renderClientId
        // Older DSH hosts may omit source.rpcId. Keep their count-based acknowledgement.
        val echoed = newUsers.any { it.renderClientId == pendingClientId || it.renderClientId == null }
        if (echoed) {
            pendingOptimisticMessage = null
            if (pendingClientId.isNullOrBlank() ||
                enrichedMsgs.any { it.role == MessageRole.USER && it.renderClientId == pendingClientId }
            ) {
                enrichedMsgs
            } else {
                val echoedIdx = enrichedMsgs.indices
                    .asSequence()
                    .filter { enrichedMsgs[it].role == MessageRole.USER }
                    .drop(pendingOpt.baseUserCount)
                    .firstOrNull { enrichedMsgs[it].renderClientId == null }
                val echoedMsg = echoedIdx?.let(enrichedMsgs::get)
                val echoedSeq = echoedMsg?.sequence
                if (echoedIdx != null && echoedMsg != null && echoedSeq != null) {
                    transcript.bindUserRenderClientId(echoedSeq, pendingClientId)
                    enrichedMsgs.toMutableList().also { list ->
                        list[echoedIdx] = echoedMsg.copy(renderClientId = pendingClientId)
                    }
                } else {
                    enrichedMsgs
                }
            }
        } else {
            enrichedMsgs + pendingOpt.message.copy(conversationId = sessionId)
        }
    } else {
        enrichedMsgs
    }
    _messages.value = msgs
    bindPendingCheckpoints(sessionId, enrichedMsgs)
    val nowRunning = transcript.isRunning
    val justFinished = lastFollowRunning && !nowRunning
    lastFollowRunning = nowRunning
    _isStreaming.value = nowRunning || (pendingOptimisticMessage != null)
    if (justFinished) {
        refreshAccountBalanceIfDue()
    }
    refreshRunState(sessionId)
    if (!includeHeavyMetadata) return

    _queuedMessages.value = transcript.queuedMessages()
    publishDshSessionControls(sessionId, transcript)
    _actionCards.value = transcript.activeActionCards()
    _goalState.value = transcript.currentGoal
    _agentTeamState.value = transcript.currentAgentTeam
    val missingImages = transcript.missingImageRefs()
    if (missingImages.isNotEmpty()) {
        hydrateImages(missingImages)
    }
    updateTelemetry(sessionId, msgs)
    // Projection-only frames do not change the events or stream timings in the ledger.
    if (transcript.trajectoryNeedsPublish) {
        _trajectory.value = transcript.buildTrajectorySnapshot()
        transcript.trajectoryNeedsPublish = false
    }
    val rawUpdatedTitle = transcript.sessionTitle?.trim()?.takeIf { it.isNotBlank() }
    val existingTitle = _currentConversation.value?.takeIf { it.id == sessionId }?.title
        ?: _conversations.value.firstOrNull { it.id == sessionId }?.title
    val appTitleLang = ai.antigem.data.agent.resolveAppTitleLanguage(context)
    val updatedTitle = if (appTitleLang == ai.antigem.data.agent.AppTitleLanguage.ZH_HANS && sessionId !in manuallyRenamedSessions) {
        if (rawUpdatedTitle != null && ai.antigem.data.agent.titleMatchesAppLanguage(rawUpdatedTitle, appTitleLang)) {
            preferredLocalizedTitles[sessionId] = rawUpdatedTitle
            rawUpdatedTitle
        } else {
            val localizedFallback = preferredLocalizedTitles[sessionId]
                ?.takeIf { ai.antigem.data.agent.containsCjk(it) }
                ?: existingTitle?.takeIf { !isDshPlaceholderTitle(it) && ai.antigem.data.agent.containsCjk(it) }
                ?: msgs.firstOrNull { it.role == ai.antigem.domain.model.MessageRole.USER }
                    ?.content
                    ?.let { ai.antigem.data.agent.fallbackFirstMessageTitle(it) }
                    ?.takeIf { ai.antigem.data.agent.containsCjk(it) }
            if (localizedFallback != null) {
                preferredLocalizedTitles[sessionId] = localizedFallback
                if (rawUpdatedTitle != null || justFinished) {
                    scheduleAutoRenameLocalizedTitle(
                        sessionId = sessionId,
                        targetTitle = localizedFallback,
                        rejectedRemoteTitle = rawUpdatedTitle.orEmpty(),
                    )
                }
                localizedFallback
            } else {
                rawUpdatedTitle
            }
        }
    } else {
        rawUpdatedTitle
    }
    _currentConversation.updateFocusedConversation(sessionId) { current ->
        if (activeTranscript !== transcript) current else current.copy(
            title = updatedTitle ?: current.title,
            isRunning = transcript.isRunning,
        )
    }
    val list = _conversations.value
    val idx = list.indexOfFirst { it.id == sessionId }
    if (idx >= 0) {
        val existing = list[idx]
        val nextTitle = updatedTitle ?: existing.title
        if (existing.isRunning != transcript.isRunning || existing.title != nextTitle) {
            _conversations.value = list.toMutableList().also {
                it[idx] = existing.copy(isRunning = transcript.isRunning, title = nextTitle)
            }
        }
    }
}

internal fun DshBackendService.updateTelemetry(sessionId: String, messages: List<ChatMessage>) {
    val usages = messages.mapNotNull { it.tokenUsage }
    val transcript = activeTranscript
    val hostWindow = transcript?.contextWindow
    val hostOccupancy = transcript?.contextOccupancyTokens
    val hostThreshold = transcript?.autoCompactionThresholdTokens
    val isCompacting = (transcript != null && transcript.isRunning && transcript.isCompacting) ||
        (localCompactingSessionId == sessionId)
    val compactionCount = transcript?.contextCompactionCount ?: 0
    val lastCompaction = transcript?.lastContextCompaction
    if (usages.isEmpty() && hostWindow == null && hostOccupancy == null && !isCompacting && compactionCount == 0) {
        if (_contextState.value.isCompacting) {
            _contextState.value = ContextWindowState.EMPTY
        }
        return
    }
    val now = System.currentTimeMillis()
    var totalIn = 0L
    var totalOut = 0L
    var totalReason = 0L
    var totalCacheRead = 0L
    var totalCacheWrite = 0L
    var totalDur = 0L
    var totalReq = 0
    var costSum = 0.0
    var pricedCount = 0
    var currencyConflict = false
    var hasUnpricedAssistant = messages.any { it.role == MessageRole.ASSISTANT && it.tokenUsage == null }
    var hasEstimate = false
    var costCurrency: String? = null
    val fallbackModelId = draftModelId.trim().ifBlank { "unknown" }
    val byModel = LinkedHashMap<String, ModelUsageRecord>()
    for (u in usages) {
        val reqs = if (u.requestCount > 0) u.requestCount else 1
        totalIn += u.promptTokens
        totalOut += u.outputTokens
        totalReason += u.reasoningTokens
        totalCacheRead += u.cachedTokens
        totalCacheWrite += u.cacheCreationTokens
        totalDur += u.durationMs
        totalReq += reqs
        val cost = u.costUsd
        val currency = u.costCurrency
        var validCost = false
        if (cost == null || !cost.isFinite() || cost < 0.0 || currency.isNullOrBlank()) {
            hasUnpricedAssistant = true
        } else if (costCurrency != null && currency != costCurrency) {
            currencyConflict = true
        } else {
            validCost = true
            costSum += cost
            costCurrency = currency
            pricedCount++
            if (!u.costDetail.isNullOrBlank()) hasEstimate = true
        }
        val modelId = u.model?.trim()?.takeIf { it.isNotBlank() } ?: fallbackModelId
        val prev = byModel[modelId]
        byModel[modelId] = ModelUsageRecord(
            modelId = modelId,
            requestCount = (prev?.requestCount ?: 0) + reqs,
            inputTokens = ((prev?.inputTokens?.toLong() ?: 0L) + u.promptTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            outputTokens = ((prev?.outputTokens?.toLong() ?: 0L) + u.outputTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            reasoningTokens = ((prev?.reasoningTokens?.toLong() ?: 0L) + u.reasoningTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            cacheReadTokens = ((prev?.cacheReadTokens?.toLong() ?: 0L) + u.cachedTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            cacheWriteTokens = ((prev?.cacheWriteTokens?.toLong() ?: 0L) + u.cacheCreationTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            costUsd = if (validCost) (prev?.costUsd ?: 0.0) + cost!! else prev?.costUsd,
        )
    }
    val hasCost = pricedCount > 0 && !currencyConflict
    if (hasCost && hasUnpricedAssistant) hasEstimate = true
    if (usages.isNotEmpty()) _sessionUsage.value = SessionUsageSummary(
        conversationId = sessionId,
        totalInputTokens = totalIn,
        totalOutputTokens = totalOut,
        totalReasoningTokens = totalReason,
        totalCacheReadTokens = totalCacheRead,
        totalCacheWriteTokens = totalCacheWrite,
        totalRequests = totalReq,
        totalDurationMs = totalDur,
        totalCostUsd = if (hasCost) costSum else null,
        costCurrency = costCurrency.takeIf { hasCost },
        source = if (hasCost && hasEstimate) MetricSource.ESTIMATED else MetricSource.EXACT,
        modelRecords = byModel.values.toList(),
        updatedAtMs = now
    )
    val latest = usages.lastOrNull()
    val usageUsed = latest?.let {
        (it.promptTokens + it.cachedTokens + it.cacheCreationTokens).takeIf { v -> v > 0 } ?: it.totalTokens
    } ?: 0
    // contextPressure 投影 = 上次采样 + 之后的上下文增减，代表「下一次请求」的占用；
    // 按消息 usage 拼出来的值在压缩或剪枝之后会停在旧数字上，看起来就不准。
    val currentUsed = hostOccupancy ?: usageUsed
    val activeModelId = draftModelId.takeIf { it.isNotBlank() }
    val catalogMax = _availableModels.value.firstOrNull { it.id == activeModelId }?.nativeMaxTokens
        ?.takeIf { it > 0 }
    val maxCtx = hostWindow ?: catalogMax
    _contextState.value = ContextWindowState(
        currentTokens = if (currentUsed > 0) MetricValue.exact(currentUsed, now) else MetricValue.unknown(),
        maxContextTokens = if (maxCtx != null) MetricValue.exact(maxCtx, now) else MetricValue.unknown(),
        autoCompactionThresholdTokens = if (hostThreshold != null) MetricValue.exact(hostThreshold, now) else MetricValue.unknown(),
        isCompacting = isCompacting,
        compactionCount = compactionCount,
        lastCompaction = lastCompaction,
        modelId = activeModelId,
        updatedAtMs = now
    )
}

internal fun DshBackendService.preferredPricingCurrency(): String {
    val localeDefault = if (context.resources.configuration.locales[0].language.startsWith("zh", ignoreCase = true)) {
        "CNY"
    } else {
        "USD"
    }
    val balance = accountManager.state.value.balance ?: return localeDefault
    val wallets = (balance.recharge + balance.bonus).mapNotNull { w ->
        val normalized = when (w.currency.trim().uppercase(java.util.Locale.US)) {
            "CNY", "RMB" -> "CNY"
            "USD" -> "USD"
            else -> null
        } ?: return@mapNotNull null
        normalized to (w.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: 0.0)
    }
    if (wallets.isEmpty()) return localeDefault
    val positive = wallets.filter { it.second > 0.0 }.map { it.first }.distinct()
    val candidates = positive.ifEmpty { wallets.map { it.first }.distinct() }
    return candidates.singleOrNull()
        ?: if (localeDefault in candidates) localeDefault else candidates.first()
}

internal fun DshBackendService.pricedTranscriptMessages(transcript: DshTranscript): List<ChatMessage> =
    transcript.toChatMessagesImpl(DshTurnCostContext(
        currency = preferredPricingCurrency(),
        language = context.resources.configuration.locales[0].language,
        fallbackModelId = draftModelId.takeIf { it.isNotBlank() }
    ))

internal fun DshBackendService.refreshAccountBalanceIfDue() {
    if (!accountManager.state.value.signedIn) return
    val now = System.currentTimeMillis()
    val last = lastBalanceRefreshAtMs.get()
    if (now - last < 30_000L) return
    if (!lastBalanceRefreshAtMs.compareAndSet(last, now)) return
    scope.launch {
        runCatching { accountManager.refreshBalanceOnly() }.getOrNull() ?: return@launch
        val transcript = activeTranscript ?: return@launch
        val sessionId = _currentConversation.value?.id?.takeIf { it.isNotBlank() } ?: return@launch
        kotlinx.coroutines.withContext(transcriptWorker) {
            if (activeTranscript === transcript && _currentConversation.value?.id == sessionId) {
                val enriched = pricedTranscriptMessages(transcript)
                _messages.value = enriched
                updateTelemetry(sessionId, enriched)
            }
        }
    }
}

internal fun DshBackendService.resolveHydratedImagePath(sessionId: String, attachmentId: String): String? {
    val key = "$sessionId:$attachmentId"
    hydratedImagePaths[key]?.let { path ->
        if (File(path).isFile) return path
    }
    val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
    val safeId = attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val existing = dir.listFiles { _, name ->
        val extension = name.lastIndexOf('.')
        val stemEnd = if (extension < 0) name.length else extension
        stemEnd == safeId.length && name.startsWith(safeId)
    }?.firstOrNull(File::isFile)
    if (existing != null) {
        hydratedImagePaths[key] = existing.absolutePath
        return existing.absolutePath
    }
    return null
}

internal fun DshBackendService.hydrateHistoricalImages(
    sessionId: String,
    refs: List<DshHistoryImage>,
    transcript: DshTranscript,
    ownerScope: CoroutineScope,
    imageReads: Semaphore,
) {
    val client = rpc ?: return
    for (ref in refs) {
        val key = "$sessionId:${ref.attachmentId}"
        val fetch = transcript to key
        if (!inFlightImageFetches.add(fetch)) continue
        // Own passive historical reads by this follow job, not by the service for all sessions.
        ownerScope.launch(Dispatchers.IO) {
            try {
                imageReads.withPermit {
                    fun owns() = rpc === client && activeTranscript === transcript && _currentConversation.value?.id == sessionId
                    if (!owns()) return@withPermit
                    val bytes = client.readAttachment(sessionId, ref) ?: return@withPermit
                    if (!owns()) return@withPermit
                    val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
                    dir.mkdirs()
                    val ext = when (ref.mediaType?.lowercase()) {
                        "image/jpeg", "image/jpg" -> "jpg"
                        "image/webp" -> "webp"
                        "image/gif" -> "gif"
                        else -> "png"
                    }
                    val safeId = ref.attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val outFile = File(dir, "$safeId.$ext")
                    outFile.writeBytes(bytes)
                    hydratedImagePaths[key] = outFile.absolutePath
                    kotlinx.coroutines.withContext(transcriptWorker) {
                        if (rpc === client && activeTranscript === transcript && _currentConversation.value?.id == sessionId) {
                            _messages.value = pricedTranscriptMessages(transcript)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "hydrate image failed: " + e.javaClass.simpleName)
            }
        }.invokeOnCompletion { inFlightImageFetches.remove(fetch) }
    }
}
