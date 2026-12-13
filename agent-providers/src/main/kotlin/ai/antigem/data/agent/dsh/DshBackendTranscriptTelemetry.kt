package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MessageRole
import java.io.File
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG

// Session following, transcript publishing, historical image hydration, telemetry, and turn balance/cost tracking.

internal fun DshBackendService.refreshRunState(sessionId: String?) {
    val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
    val approvalsForSession = _pendingApprovals.value.count { it.sessionId.isBlank() || it.sessionId == sid }
    val questionsForSession = _pendingQuestions.value.count { it.sessionId.isBlank() || it.sessionId == sid }
    val transcript = activeTranscript
    val compactingCommand = localCompactingSessionId == sid
    _runState.value = if (transcript != null) {
        transcript.runSnapshot(
            hasPendingApproval = approvalsForSession > 0,
            hasPendingQuestion = questionsForSession > 0,
            pendingApprovalCount = approvalsForSession,
            pendingInputCount = questionsForSession,
            isCompactingOverride = compactingCommand
        )
    } else {
        val phase = when {
            approvalsForSession > 0 -> AgentRunPhase.WAITING_APPROVAL
            questionsForSession > 0 -> AgentRunPhase.WAITING_INPUT
            compactingCommand -> AgentRunPhase.COMPACTING
            _isStreaming.value -> AgentRunPhase.WAITING_MODEL
            else -> AgentRunPhase.IDLE
        }
        AgentRunSnapshot(
            conversationId = sid,
            agent = AgentKind.DSH,
            phase = phase,
            updatedAtMs = System.currentTimeMillis(),
            pendingApprovalCount = approvalsForSession,
            pendingInputCount = questionsForSession
        )
    }
}

internal fun DshBackendService.startFollowingSession(sessionId: String) {
    pendingTurnBalance.get()?.takeIf { it.sessionId != sessionId }?.let {
        pendingTurnBalance.compareAndSet(it, null)
    }
    followJob?.cancel()
    val sessionCwd = _currentConversation.value?.workingDirectory
        ?: _conversations.value.firstOrNull { it.id == sessionId }?.workingDirectory
    val transcript = DshTranscript(
        conversationId = sessionId,
        sessionCwd = sessionCwd,
        resolveCachedImagePath = { attId -> resolveHydratedImagePath(sessionId, attId) }
    )
    activeTranscript = transcript
    val opt = pendingOptimisticMessage
    if (opt != null && (opt.sessionId.isBlank() || opt.sessionId == sessionId)) {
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
    _planModeActive.value = false
    localCompactingSessionId = null
    _actionCards.value = emptyList()
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY

    lastFollowRunning = false
    followJob = scope.launch(transcriptWorker) {
        val streamPublisher = AgentCoalescingTask(
            scope = this,
            context = transcriptWorker,
            intervalMs = 50L
        ) {
            publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = false)
        }
        var reconnectBackoffMs = 500L
        try {
            while (true) {
                val client = rpc ?: break
                var receivedFrame = false
                try {
                    val handle = client.openSessionFollow(sessionId)
                    handle.asFlow().collect { frame ->
                        receivedFrame = true
                        reconnectBackoffMs = 500L
                        val frameType = (frame as? JsonObject)
                            ?.get("type")
                            ?.let { (it as? JsonPrimitive)?.contentOrNull }
                        transcript.applyFollowFrame(frame)
                        if (frameType == "snapshot" && activeTranscript === transcript) {
                            agentPresetLock.value = transcript.agentPresetLock
                        }
                        if (frameType == "assistant-stream") {
                            streamPublisher.schedule()
                        } else {
                            streamPublisher.cancel()
                            publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = true)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w(TAG, "session/follow interrupted for $sessionId: ${e.message}")
                }
                streamPublisher.cancel()
                delay(reconnectBackoffMs)
                reconnectBackoffMs = if (receivedFrame) 500L else (reconnectBackoffMs * 2).coerceAtMost(8_000L)
            }
        } finally {
            streamPublisher.cancel()
        }
    }
}

internal fun DshBackendService.bindPendingLocalSentImages(sessionId: String, transcript: DshTranscript): Boolean {
    val queue = pendingLocalSentImages[sessionId] ?: return false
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
    includeHeavyMetadata: Boolean
) {
    bindPendingLocalSentImages(sessionId, transcript)
    val rawMsgs = transcript.toChatMessages()
    val enrichedMsgs = enrichMessagesWithTurnCosts(sessionId, rawMsgs)
    val pendingOpt = pendingOptimisticMessage
    val msgs = if (pendingOpt != null && (pendingOpt.sessionId.isBlank() || pendingOpt.sessionId == sessionId)) {
        val durableUserCount = enrichedMsgs.count { it.role == MessageRole.USER }
        val echoed = durableUserCount > pendingOpt.baseUserCount
        if (echoed) {
            pendingOptimisticMessage = null
            enrichedMsgs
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
    if (nowRunning && !lastFollowRunning) balanceTurnEpoch.incrementAndGet()
    lastFollowRunning = nowRunning
    _isStreaming.value = nowRunning || (pendingOptimisticMessage != null)
    if (justFinished) {
        val pending = pendingTurnBalance.get()?.takeIf { it.sessionId == sessionId }
            ?.takeIf { pendingTurnBalance.compareAndSet(it, null) }
        val lastAssistant = rawMsgs.lastOrNull {
            it.id == transcript.lastCompletedTurnAssistantId && !it.isStreaming
        }?.takeIf {
            pending != null && it.id != pending.previousAssistantId &&
                (pending.previousAssistantSeq == null || (it.sequence ?: -1) > pending.previousAssistantSeq)
        }
        if (balanceSettling.compareAndSet(false, true)) {
            val settlementEpoch = balanceTurnEpoch.get()
            scope.launch {
                try {
                    settleTurnBalanceCost(sessionId, lastAssistant, pending, settlementEpoch)
                } finally {
                    balanceSettling.set(false)
                }
            }
        }
    }
    refreshRunState(sessionId)
    if (!includeHeavyMetadata) return

    _queuedMessages.value = transcript.queuedMessages()
    _planModeActive.value = transcript.isPlanModeActive
    _actionCards.value = transcript.activeActionCards()
    _goalState.value = transcript.currentGoal
    _agentTeamState.value = transcript.currentAgentTeam
    val missingImages = transcript.missingImageRefs()
    if (missingImages.isNotEmpty()) {
        hydrateHistoricalImages(sessionId, missingImages, transcript)
    }
    transcript.currentPermissionPreset?.takeIf { it.isNotBlank() }?.let {
        _activePermissionPreset.value = it
    }
    transcript.currentAgentPreset?.takeIf { it.isNotBlank() }?.let {
        _activeAgentPreset.value = it
    }
    updateTelemetry(sessionId, msgs)
    _trajectory.value = transcript.buildTrajectorySnapshot()
    val updatedTitle = transcript.sessionTitle
    if (updatedTitle != null) {
        _currentConversation.value = _currentConversation.value?.copy(
            title = updatedTitle,
            isRunning = transcript.isRunning
        )
    } else {
        val cur = _currentConversation.value
        if (cur != null && cur.id == sessionId && cur.isRunning != transcript.isRunning) {
            _currentConversation.value = cur.copy(isRunning = transcript.isRunning)
        }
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
    val isCompacting = (transcript?.isCompacting == true) || (localCompactingSessionId == sessionId)
    val compactionCount = transcript?.contextCompactionCount ?: 0
    val lastCompaction = transcript?.lastContextCompaction
    if (usages.isEmpty() && hostWindow == null && hostOccupancy == null && !isCompacting && compactionCount == 0) return
    val now = System.currentTimeMillis()
    var totalIn = 0L
    var totalOut = 0L
    var totalReason = 0L
    var totalCacheRead = 0L
    var totalCacheWrite = 0L
    var totalDur = 0L
    var totalReq = 0
    var costSum = 0.0
    var hasCost = false
    var costCurrency: String? = null
    for (u in usages) {
        totalIn += u.promptTokens
        totalOut += u.outputTokens
        totalReason += u.reasoningTokens
        totalCacheRead += u.cachedTokens
        totalCacheWrite += u.cacheCreationTokens
        totalDur += u.durationMs
        totalReq += if (u.requestCount > 0) u.requestCount else 1
        u.costUsd?.let { cost ->
            costSum += cost
            hasCost = true
            if (costCurrency == null && !u.costCurrency.isNullOrBlank()) {
                costCurrency = u.costCurrency
            }
        }
    }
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
        costCurrency = costCurrency,
        source = MetricSource.EXACT,
        updatedAtMs = now
    )
    val latest = usages.lastOrNull()
    val usageUsed = latest?.let {
        (it.promptTokens + it.cachedTokens + it.cacheCreationTokens).takeIf { v -> v > 0 } ?: it.totalTokens
    } ?: 0
    // contextPressure 投影 = 上次采样 + 之后的上下文增减，代表「下一次请求」的占用；
    // 按消息 usage 拼出来的值在压缩或剪枝之后会停在旧数字上，看起来就不准。
    val currentUsed = hostOccupancy ?: usageUsed
    val activeModelId = _selectedModelId.value.takeIf { it.isNotBlank() }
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

internal fun DshBackendService.extractBalanceSnapshot(balance: ai.antigem.protocol.dsh.DshAccountBalance?): DshBalanceSnapshot? {
    if (balance == null) return null
    val all = balance.recharge + balance.bonus
    if (all.isEmpty()) return null
    val primaryCurrency = all.firstOrNull {
        it.currency.equals("CNY", ignoreCase = true) || it.currency.equals("RMB", ignoreCase = true)
    }?.currency?.uppercase(java.util.Locale.US) ?: all.first().currency.uppercase(java.util.Locale.US)
    val recharge = balance.recharge
        .filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
        .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
    val bonus = balance.bonus
        .filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
        .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
    return DshBalanceSnapshot(
        currency = primaryCurrency,
        total = recharge + bonus,
        recharge = recharge,
        bonus = bonus
    )
}

internal suspend fun DshBackendService.captureBeforeTurnBalance(sessionId: String): PendingTurnBalance? {
    balanceTurnEpoch.incrementAndGet()
    val account = accountManager.state.value
    val model = _selectedModelId.value
    // Account wallets do not price external API-key providers or overlapping account turns.
    if (!account.signedIn || (':' in model && model.substringBefore(':') != "deepseek-account") ||
        lastFollowRunning || balanceSettling.get() || pendingTurnBalance.get() != null ||
        _conversations.value.any { it.id != sessionId && it.isRunning }) return null
    // Use the existing snapshot without delaying normal sends. A missing snapshot must be
    // obtained before prompting, never asynchronously after the turn has started.
    val before = extractBalanceSnapshot(account.balance) ?: kotlinx.coroutines.withTimeoutOrNull(1_800L) {
        extractBalanceSnapshot(accountManager.refreshBalanceOnly())
    } ?: return null
    if (_currentConversation.value?.id != sessionId || lastFollowRunning || balanceSettling.get()) return null
    val previous = _messages.value.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming }
    val pending = PendingTurnBalance(sessionId, before, previous?.id, previous?.sequence, account.profile?.id)
    return pending.takeIf { pendingTurnBalance.compareAndSet(null, it) }
}

internal fun DshBackendService.turnCostStorageKey(sessionId: String, msg: ChatMessage): String {
    val turnKey = msg.nativeTurnId?.takeIf { it.isNotBlank() } ?: msg.id
    return "$sessionId::$turnKey"
}

internal fun DshBackendService.loadTurnCost(storageKey: String): RecordedTurnCost? {
    turnCostCache[storageKey]?.let { return it }
    val raw = turnCostPrefs.getString(storageKey, null) ?: return null
    val parts = raw.split('|', limit = 3)
    if (parts.size < 3) return null
    val parsed = RecordedTurnCost(
        cost = parts[0].toDoubleOrNull(),
        currency = parts[1].ifBlank { "CNY" },
        detail = parts[2]
    )
    turnCostCache[storageKey] = parsed
    return parsed
}

internal fun DshBackendService.saveTurnCost(storageKey: String, record: RecordedTurnCost) {
    turnCostCache[storageKey] = record
    val serialized = "${record.cost?.toString().orEmpty()}|${record.currency}|${record.detail}"
    turnCostPrefs.edit().putString(storageKey, serialized).apply()
}

internal fun DshBackendService.formatBalanceValue(amount: Double, currency: String): String = when (currency.uppercase(java.util.Locale.US)) {
    "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.4f", amount)
    "USD" -> String.format(java.util.Locale.US, "$%.4f", amount)
    else -> String.format(java.util.Locale.US, "%.4f %s", amount, currency.uppercase(java.util.Locale.US))
}

internal fun DshBackendService.enrichMessagesWithTurnCosts(sessionId: String, messages: List<ChatMessage>): List<ChatMessage> {
    if (messages.isEmpty()) return messages
    var changed = false
    val enriched = messages.map { msg ->
        if (msg.role != MessageRole.ASSISTANT) return@map msg
        val record = loadTurnCost(turnCostStorageKey(sessionId, msg)) ?: return@map msg
        val baseUsage = msg.tokenUsage ?: ai.antigem.domain.model.TokenUsage()
        if (baseUsage.costUsd == record.cost && baseUsage.costCurrency == record.currency && baseUsage.costDetail == record.detail) {
            return@map msg
        }
        changed = true
        msg.copy(
            tokenUsage = baseUsage.copy(
                costUsd = record.cost,
                costCurrency = record.currency,
                costDetail = record.detail
            )
        )
    }
    return if (changed) enriched else messages
}

internal suspend fun DshBackendService.settleTurnBalanceCost(
    sessionId: String,
    lastAssistant: ChatMessage?,
    pending: PendingTurnBalance?,
    settlementEpoch: Long
) {
    var after = extractBalanceSnapshot(accountManager.refreshBalanceOnly())
    val before = pending?.before ?: return
    if (after == null || lastAssistant == null) return
    if (pending.accountId != null && pending.accountId != accountManager.state.value.profile?.id) return
    if (lastAssistant.modelId?.let { ':' in it && it.substringBefore(':') != "deepseek-account" } == true) return
    if (!after.currency.equals(before.currency, ignoreCase = true)) return

    var delta = before.total - after.total
    val hasTokens = (lastAssistant.tokenUsage?.totalTokens ?: 0) > 0
    if (delta <= 0.000001 && hasTokens) {
        delay(1_200L)
        extractBalanceSnapshot(accountManager.refreshBalanceOnly())?.let { refreshed ->
            if (refreshed.currency.equals(before.currency, ignoreCase = true)) {
                after = refreshed
                delta = before.total - refreshed.total
            }
        }
    }
    val finalAfter = after ?: return
    // A second turn or another active DSH session makes the wallet delta ambiguous.
    if (balanceTurnEpoch.get() != settlementEpoch || lastFollowRunning || _conversations.value.any { it.id != sessionId && it.isRunning }) return
    if (pending.accountId != null && pending.accountId != accountManager.state.value.profile?.id) return
    val beforeText = formatBalanceValue(before.total, before.currency)
    val afterText = formatBalanceValue(finalAfter.total, finalAfter.currency)
    val record = when {
        finalAfter.total > before.total + 0.00005 -> RecordedTurnCost(
            cost = null,
            currency = finalAfter.currency,
            detail = "余额已变动 ($beforeText → $afterText)"
        )
        delta > 0.00001 -> RecordedTurnCost(
            cost = delta,
            currency = finalAfter.currency,
            detail = "$beforeText → $afterText"
        )
        else -> return
    }
    saveTurnCost(turnCostStorageKey(sessionId, lastAssistant), record)
    if (_currentConversation.value?.id == sessionId) {
        val updated = enrichMessagesWithTurnCosts(sessionId, _messages.value)
        _messages.value = updated
        updateTelemetry(sessionId, updated)
    }
}

internal fun DshBackendService.resolveHydratedImagePath(sessionId: String, attachmentId: String): String? {
    val key = "$sessionId:$attachmentId"
    hydratedImagePaths[key]?.let { path ->
        if (File(path).isFile) return path
    }
    val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
    val safeId = attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val existing = dir.listFiles()?.firstOrNull { it.nameWithoutExtension == safeId && it.isFile }
    if (existing != null) {
        hydratedImagePaths[key] = existing.absolutePath
        return existing.absolutePath
    }
    return null
}

internal fun DshBackendService.hydrateHistoricalImages(
    sessionId: String,
    refs: List<DshHistoryImage>,
    transcript: DshTranscript
) {
    val client = rpc ?: return
    for (ref in refs) {
        val key = "$sessionId:${ref.attachmentId}"
        if (!inFlightImageFetches.add(key)) continue
        scope.launch {
            try {
                val bytes = client.readAttachment(sessionId, ref) ?: return@launch
                if (rpc !== client || activeTranscript !== transcript) return@launch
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
                        _messages.value = enrichMessagesWithTurnCosts(sessionId, transcript.toChatMessages())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "hydrate image failed: " + e.javaClass.simpleName)
            } finally {
                inFlightImageFetches.remove(key)
            }
        }
    }
}
