package ai.antigem.data.agent.acp

import ai.antigem.core.resources.R
import android.app.Application
import android.util.Base64
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RustAcpSocket
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.SupplementDelivery
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.AcpConnection
import ai.antigem.protocol.acp.AcpRpcException
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import ai.antigem.data.agent.acp.AcpChatBackend.*
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.CONTINUATION_PREFIX
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.int
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.replaceLast

internal fun AcpChatBackend.sendPromptWithReceiptImpl(conversationId: String, content: String, attachments: List<ChatAttachment>,
    onNotSent: (String) -> Unit, firstPrompt: AcpFirstPrompt? = null, onDispatched: (() -> Unit)? = null,
): Boolean {
    if (hasLocalTeamOwner(conversationId)) return false // A team owns its child turn until it settles.
    val session = stateOrNull(conversationId) ?: return false
    if (session.elicitations.isNotEmpty() || (session.transcript.provider.id == "agy" && session.approvals.isNotEmpty()) ||
        executionUnavailable(conversationId) != null || (content.isBlank() && attachments.isEmpty())) return false
    if (session.transcript.provider.usesManagedAgyAccount && agyAuthBusy(session.transcript.runtimeId)) return false
    val executor = executors[conversationId]
    if (executor?.cancel?.isActive == true) return false
    if (firstPrompt != null && (session.busy || !firstPrompt.ownsConnection())) return false
    if (session.busy) {
        if (!session.canSteer || executor?.steering?.isActive == true) return false
        return steer(conversationId, content, onNotSent, attachments)
    } else {
        if (executor?.turn?.isActive == true || executor?.steering?.isActive == true) return false
        return sendImpl(conversationId, content, attachments, onNotSent, firstPrompt = firstPrompt,
            onDispatched = onDispatched, showDeliveryFeedback = true).also {
                if (it) allowExplicitProviderUse(conversationId)
            }
    }
}

/** Resolve only explicitly requested AGY plugin bindings; ordinary sends need no CLI subprocess. */
internal suspend fun AcpChatBackend.agyWirePrompt(id: String, text: String): String {
    fun nativeCommands() = controls(id)?.commands.orEmpty().map {
        ai.antigem.data.remote.SlashCommandItem(it.label, "/" + it.id.trimStart('/'), it.description,
            "command", argumentHint = it.argumentHint)
    }
    val expansion = ai.antigem.data.agent.agy.AgyPromptExpansion
    val plugins = if (expansion.needsPluginInventory(text, nativeCommands())) {
        val runtime = checkNotNull(runtimeForSession(id)) { "AGY 会话原运行环境不可用。" }
        ai.antigem.data.agent.agy.AgyNativePluginManager(app).inspectForSession(runtime).plugins
    } else null
    return expansion.expand(text, nativeCommands(), plugins)
}

internal fun AcpChatBackend.sendImpl(
    id: String, text: String, attachments: List<ChatAttachment>, onNotSent: (String) -> Unit = {},
    compactClient: AcpClient? = null, compactSession: String = "",
    firstPrompt: AcpFirstPrompt? = null, onDispatched: (() -> Unit)? = null,
    showDeliveryFeedback: Boolean = false, teamRow: ChatMessage? = null,
): Boolean {
    if (text.isBlank() && attachments.isEmpty()) return false
    val optimisticUser = teamRow ?: ChatMessage(
        conversationId = id,
        role = MessageRole.USER,
        content = text,
        attachments = attachments.map { if (it.path.isBlank()) it else it.copy(base64 = null) }
    )
    val optimisticAssistant = ChatMessage(
        conversationId = id,
        role = MessageRole.ASSISTANT,
        content = "",
        isStreaming = true
    )
    val optimisticIds = setOf(optimisticUser.id, optimisticAssistant.id)
    return run(
        id = id,
        generating = true,
        requiredClient = firstPrompt?.client ?: compactClient,
        onNotSent = onNotSent,
        onStarted = {
            change(id, persist = false) {
                it.copy(
                    busy = true,
                    generating = true,
                    error = null,
                    turnPhase = AgentRunPhase.WAITING_MODEL,
                    promptTurnId = optimisticUser.id,
                    promptOutcome = null,
                    openCodeCompactionId = null,
                    transcript = it.transcript.copy(
                        messages = if (firstPrompt == null) {
                            val stagedAssistant = optimisticAssistant.copy(
                                nativeTurnId = acpNextAssistantTurnId(id, it.transcript.messages)
                            )
                            it.transcript.messages + listOf(optimisticUser, stagedAssistant)
                        } else it.transcript.messages
                    )
                )
            }
        },
        onRollback = {
            change(id, persist = false) {
                it.copy(
                    transcript = it.transcript.copy(
                        messages = it.transcript.messages.filterNot { msg -> msg.id in optimisticIds && msg.id != teamRow?.id }
                    )
                )
            }
        }
    ) { executor, client, retained ->
    val current = state(id).transcript
    val guardedInitialSend = current.awaitingFirstPrompt || firstPrompt != null
    val wireText = if (compactClient == null && current.provider.id == "agy") agyWirePrompt(id, text) else text
    val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
    val allowEmbeddedBlobs = allowsAgyEmbeddedBlobs(id, client)
    val preparedInput = preparePromptAttachments(id, client, runtime, attachments)
    val prepared = preparedInput.prepared
    val embedded = preparedInput.embedded
    require(text.isNotBlank() || prepared.isNotEmpty()) { "请输入消息或选择受支持的附件" }
    // Keep slash commands byte-for-byte native. The transcript still stores the user's own text.
    val accountKey = current.accountIdentity?.let {
        java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    }.orEmpty()
    val contextKey = "acp:${current.runtimeId}:${current.provider.id}:$id:${current.conversation.sessionId}:$accountKey"
    val facts = runtimeForSession(id)?.promptFacts
    val localFacts = facts != null && !AuthPreferences.isRemoteEndpoint()
    val ctxAgent = current.conversation.agent.name
    val ctxModel = controls(id)?.modelId?.takeIf { it.isNotBlank() } ?: current.conversation.modelId.takeIf { it.isNotBlank() }
    val ctxWorkspace = current.conversation.workspaceUri
    val recallAgent = current.conversation.agent
    val allowMemoryWrite = ai.antigem.data.memory.AgentMemory.canWrite(recallAgent)
    val context = if (wireText.isNotBlank() && !wireText.trimStart().startsWith("/")) {
        ai.antigem.data.context.GlobalContext.prepare(
            contextKey,
            !current.continuationPending && current.messages.any { it.role == MessageRole.USER && it.id !in optimisticIds },
            wireText,
            includeBuiltIn = localFacts, facts = facts,
            agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
            includeMemoryWrite = allowMemoryWrite,
        )
    } else wireText to null
    val recallScope = if (!AuthPreferences.isRemoteEndpoint() &&
        ai.antigem.data.memory.AgentMemory.canRecall(recallAgent)) {
        ai.antigem.data.local.RustPublicServices.sharedMemoryScope()
    } else null
    val memoryBlock = if (recallScope != null && wireText.isNotBlank() && !wireText.trimStart().startsWith("/")) {
        val recalled = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            ai.antigem.data.memory.MemoryBridgeClient.recall(
                ctxWorkspace, text, recallScope, ai.antigem.data.memory.AgentMemory.listLimit.value
            )
        }
        ai.antigem.data.memory.AgentMemory.recallText(contextKey, recallScope, recalled, force = current.continuationPending)
            .takeIf { ai.antigem.data.memory.AgentMemory.canRecall(recallAgent) }
    } else if (AuthPreferences.isRemoteEndpoint() && wireText.isNotBlank() && !wireText.trimStart().startsWith("/") &&
        ai.antigem.data.memory.AgentMemory.wants(contextKey, current.conversation.agent)
    ) {
        kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            ai.antigem.data.memory.MemoryBridgeClient.context(
                project = ctxWorkspace,
                agent = current.conversation.agent.name.lowercase(),
                message = wireText,
                limit = ai.antigem.data.memory.AgentMemory.listLimit.value
            ).getOrNull()?.text?.takeIf { it.isNotBlank() }
        }
    } else null
    val promptWithMemory = if (memoryBlock != null && context.first.isNotBlank()) {
        val hiddenMem = ai.antigem.data.remote.PromptExpansion.hidden(memoryBlock)
        if (current.conversation.agent == AgentKind.DSH) "${context.first}\n\n$hiddenMem"
        else "$hiddenMem\n\n${context.first}"
    } else context.first
    val blocks = buildJsonArray {
        if (current.continuationPending && current.provider.id != "agy") {
            val history = current.messages.take(current.previousMessageCount).takeLast(12)
            val context = buildJsonArray {
                for (message in history) add(buildJsonObject {
                    put("role", message.role.name.lowercase())
                    put("content", message.content.takeLast(1_500))
                })
            }
            if (context.isNotEmpty()) add(buildJsonObject {
                put("type", "text")
                put("text", "$CONTINUATION_PREFIX$context\n")
            })
        }
        if (promptWithMemory.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", promptWithMemory) })
        addPromptAttachmentBlocks(this, client, runtime, prepared, embedded)
    }
    require(blocks.isNotEmpty()) { "请输入消息或选择受支持的附件" }
    check(embedded.none { it?.obj("resource")?.get("blob") != null } || allowsAgyEmbeddedBlobs(id, client)) {
        app.getString(R.string.chat_send_changed)
    }
    checkAccount(id)
    executionUnavailable(id)?.let { error(it) }
    val user = optimisticUser.copy(
        attachments = prepared.map { if (it.path.isBlank()) it else it.copy(base64 = null) }
    )
    val checkpointStorage = ProjectCheckpoints.storageScope(runtimeForSession(id)?.id ?: "unavailable")
    val checkpointEligible = compactClient == null && !AuthPreferences.isRemoteEndpoint() &&
        ProjectCheckpoints.mayCheckpoint(current.conversation.workspaceUri, checkpointStorage)
    val checkpointUser = if (checkpointEligible) {
        ProjectCheckpoints.beforeTurn(current.conversation.agent, id, current.conversation.workspaceUri,
            user.id, text, storage = checkpointStorage)
        user.copy(checkpointKey = user.id)
    } else user
    currentCoroutineContext().ensureActive()
    checkAccount(id)
    executionUnavailable(id)?.let { error(it) }
    // No fallback to an ordinary prompt if the provider withdrew the command during preparation.
    if (compactClient != null && (client !== compactClient || !client.isOpen ||
            state(id).transcript.compactCommand(compactSession) != text ||
            blocks != compactPromptBlocks() ||
            state(id).approvals.isNotEmpty() || state(id).elicitations.isNotEmpty() ||
            executor.cancel?.isActive == true)) return@run
    fun retainSubmittedUser() {
        change(id, persist = true) {
            val conversation = it.transcript.conversation
            val existingAssistant = it.transcript.messages.firstOrNull { message -> message.id == optimisticAssistant.id }
            val withoutOptimistic = it.transcript.messages.filterNot { message -> message.id in optimisticIds }
            // A native wake may have emitted narration while attachments were prepared.
            // Close that presentation segment without terminating its native tools.
            val history = if (current.provider.id == "agy") withoutOptimistic.map { message ->
                if (message.id == executor.backgroundMessageId) finishAcpMessage(message, terminateUnfinishedWork = false)
                else message
            } else withoutOptimistic
            val assistant = (existingAssistant ?: optimisticAssistant).let { msg ->
                if (!msg.nativeTurnId.isNullOrBlank()) msg
                else msg.copy(nativeTurnId = acpNextAssistantTurnId(id, history))
            }
            it.copy(transcript = it.transcript.copy(
                conversation = conversation.copy(
                    title = if (conversation.title == "New Chat") text.take(60).ifBlank { "ACP" } else conversation.title,
                    updatedAt = System.currentTimeMillis(),
                ),
                messages = history + listOf(
                    checkpointUser,
                    assistant,
                ),
                awaitingFirstPrompt = false,
            ))
        }
        // Once retained, a later response error must not also resurrect an unsent draft.
        retained()
        executor.backgroundMessageId = null
    }
    var firstWritten = false
    val background = if (showDeliveryFeedback) prepareBackgroundPrompt(id, executor, client, checkpointUser.id) else null
    suspend fun submitNative(content: JsonArray, onNativeDispatched: (() -> Unit)? = null): JsonObject {
        val dispatched = {
            if (background != null && executor.backgroundPrompt !== background) {
                executor.backgroundPrompt = background
                signalBackgroundReadinessChanged()
            }
            onNativeDispatched?.invoke()
            Unit
        }
        if (!guardedInitialSend || firstWritten) return client.prompt(current.conversation.sessionId, content, dispatched)
        return try {
            val response = client.guardedFirstPrompt(current.conversation.sessionId, content,
                beforeWrite = {
                    val ownsNativeSession = executors[id] === executor && executor.client === client && client.isOpen &&
                        stateOrNull(id)?.transcript?.conversation?.sessionId == current.conversation.sessionId
                    if (!ownsNativeSession || (firstPrompt != null && (!firstPrompt.ownsConnection() || !firstPrompt.beginWire()))) {
                        throw CancellationException("ACP first send was cancelled before dispatch")
                    }
                    if (firstPrompt != null) {
                        // A send waiting on the connection has no optimistic assistant yet.
                        change(id) { state -> state.copy(transcript = state.transcript.copy(
                            messages = state.transcript.messages + optimisticAssistant.copy(
                                nativeTurnId = acpNextAssistantTurnId(id, state.transcript.messages)
                            )
                        )) }
                    }
                },
                onDispatched = {
                    firstWritten = true
                    retained()
                    try {
                        if (executors[id] === executor && stateOrNull(id)?.transcript?.conversation?.sessionId ==
                            current.conversation.sessionId) retainSubmittedUser()
                    } finally {
                        onDispatched?.invoke()
                    }
                    dispatched()
                },
            )
            if (teamRow != null && response.str("stopReason") == "end_turn" &&
                (response["error"] == null || response["error"] == JsonNull)) {
                change(id, persist = true) { it.copy(transcript = it.transcript.finishTeamRow(teamRow.id, accepted = true)) }
            }
            response
        } finally {
            if (teamRow != null) change(id, persist = true) {
                it.copy(transcript = it.transcript.finishTeamRow(teamRow.id, accepted = false))
            }
        }
    }
    if (!guardedInitialSend) retainSubmittedUser()
    val promptStartedAt = android.os.SystemClock.elapsedRealtime()
    suspend fun observeSubmittedPrompt(
        remainsOriginal: () -> Boolean = { true },
        submit: suspend () -> JsonObject,
    ): JsonObject = if (showDeliveryFeedback) observePromptDelivery(
        id, current.conversation.sessionId, executor, checkpointUser.id, optimisticAssistant.id,
        userRetained = { (!guardedInitialSend || firstWritten) && remainsOriginal() },
        submit = submit,
    ) else submit()
    val result = if (current.provider.id == "agy" && client.supportsAgyPromptSteering) coroutineScope {
        val chain = AgyAcpPromptChain(
            scope = this,
            send = { content, dispatched -> submitNative(content, dispatched) },
            onReady = { ready ->
                if (executors[id] === executor) change(id) {
                    it.copy(canSteer = ready && executor.cancel?.isActive != true)
                }
            },
            onSuperseded = { response ->
                // Preserve native replies for diagnostics, without summing ambiguous usage scopes.
                transcriptStore.append(id, buildJsonObject {
                    put("method", "session/prompt")
                    put("superseded", true)
                    val result = response.getOrNull()
                    if (result != null) put("result", result)
                    else put("error", (response.exceptionOrNull() as? AcpRpcException)?.error
                        ?: JsonPrimitive("Superseded ACP request failed"))
                })
            },
        )
        executor.nativePromptChain = chain
        try {
            check(chain.start(blocks))
            // Supplement requests settle their own rows; don't tag the original with their outcome.
            observeSubmittedPrompt(remainsOriginal = { !chain.hasSuccessor }) { chain.awaitFinal() }
        } finally {
            executor.nativePromptChain = null
        }
    } else {
        change(id) { it.copy(canSteer = client.supportsSteeringExtension) }
        observeSubmittedPrompt { submitNative(blocks) }
    }
    if (executors[id] !== executor || stateOrNull(id)?.promptTurnId != optimisticUser.id) return@run
    // ACP v1 ends the foreground turn when session/prompt returns.
    // An exact native response is terminal evidence; merely writing a prompt is not.
    localTeamOwner(id)?.nativeStopReason = result.str("stopReason")
    if (background != null && executor.backgroundPrompt === background) {
        background.terminal = acpBackgroundTerminal(result.str("stopReason"))
        background.returned = true
        signalBackgroundReadinessChanged()
    }
    // Measure the whole visible turn, including steering and permission waits.
    val responseDurationMs = (android.os.SystemClock.elapsedRealtime() - promptStartedAt)
        .takeIf { it > 0L }
    if (result.str("stopReason") == "end_turn") {
        context.second?.let {
            ai.antigem.data.context.GlobalContext.markAccepted(
                contextKey, it, includeBuiltIn = localFacts, facts = facts,
                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                includeMemoryWrite = allowMemoryWrite,
            )
        }
        if (memoryBlock != null) {
            if (recallScope != null) ai.antigem.data.memory.AgentMemory.markRecall(contextKey, recallScope, memoryBlock)
            else ai.antigem.data.memory.AgentMemory.markSent(contextKey)
        }
    }
    transcriptStore.append(id, buildJsonObject { put("method", "session/prompt"); put("result", result) })
    change(id, persist = true) {
        val transcript = it.transcript
        val usage = result.obj("usage")
        it.copy(transcript = transcript.copy(
            messages = transcript.messages.replaceLast { message ->
                // AGY may end a prompt while native daemon work is still alive.
                finishAcpMessage(message, terminateUnfinishedWork =
                    current.provider.id != "agy" || result.str("stopReason") != "end_turn"
                ).copy(rawPayload = result.toString(),
                    responseDurationMs = responseDurationMs,
                    nativeReportedTokens = if (current.provider.id == "agy") usage?.let { native ->
                        listOf("inputTokens", "outputTokens", "cachedReadTokens", "cachedWriteTokens",
                            "totalTokens", "thoughtTokens").mapNotNull { key ->
                            (native[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                                ?.takeIf { it >= 0 }?.let { key to it }
                        }.toMap()
                    } else null,
                    tokenUsage = usage?.takeIf { data ->
                    // TokenUsage has non-null integer fields. Never turn omitted AGY
                    // categories into reported zeros or include them in exact totals.
                    current.provider.id != "agy" || listOf("inputTokens", "outputTokens", "cachedReadTokens",
                        "cachedWriteTokens", "totalTokens", "thoughtTokens").all { key ->
                        (data[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.let { it >= 0 } == true
                    }
                }?.let { data ->
                    fun tokenInt(vararg keys: String): Int = keys.firstNotNullOfOrNull { key ->
                        (data[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
                    } ?: 0
                    val prompt = tokenInt("inputTokens", "input_tokens", "promptTokens", "prompt_tokens")
                    val output = tokenInt("outputTokens", "output_tokens", "completionTokens", "completion_tokens")
                    val cached = tokenInt("cachedReadTokens", "cached_read_tokens", "cacheReadTokens", "cache_read_input_tokens")
                    val cacheWrite = tokenInt("cachedWriteTokens", "cached_write_tokens", "cacheWriteTokens", "cache_creation_input_tokens")
                    val thought = tokenInt("thoughtTokens", "thought_tokens", "reasoningTokens", "reasoning_tokens")
                    val total = tokenInt("totalTokens", "total_tokens")
                    TokenUsage(
                        promptTokens = prompt,
                        outputTokens = output,
                        cachedTokens = cached,
                        cacheCreationTokens = cacheWrite,
                        totalTokens = if (total > 0) total else prompt + output + thought + cached + cacheWrite,
                        reasoningTokens = thought,
                    )
                })
            },
            turnResults = emptyList(),
            continuationPending = false,
        ))
    }
    val explicitOutcome = if (current.provider.id == "agy")
        AgyNativeOutcomeReader.stop(result.str("stopReason"), result["error"], System.currentTimeMillis()) else null
    change(id) {
        if (it.promptTurnId != optimisticUser.id || executors[id] !== executor) return@change it
        val hookOutcome = if (current.provider.id == "agy" && it.nativeHooksLive)
            it.nativeHookEvents.lastOrNull { event ->
                event.nativeSessionId == it.transcript.conversation.sessionId &&
                    event.event in setOf("PreInvocation", "PostInvocation", "Stop")
            }?.takeIf { event -> event.event == "Stop" && event.observedAtMs >= it.nativeActivityAtMs &&
                System.currentTimeMillis() - event.observedAtMs in 0L..30_000L }?.let { agyStopOutcome(it) }
        else null
        val nativeOutcome = if (explicitOutcome == null ||
            explicitOutcome.kind in setOf(AgyFailureKind.UNKNOWN, AgyFailureKind.INTERRUPTED))
            hookOutcome ?: explicitOutcome else explicitOutcome
        val nextPhase = nativeOutcome?.let { agyOutcomePhase(it) } ?: when (result.str("stopReason")) {
            "cancelled" -> AgentRunPhase.CANCELED
            "end_turn" -> AgentRunPhase.COMPLETED
            "max_tokens", "max_turn_requests", "refusal" -> AgentRunPhase.INTERRUPTED
            else -> AgentRunPhase.IDLE
        }
        it.copy(
            canSteer = false,
            error = nativeOutcome?.takeUnless { outcome -> outcome.kind == AgyFailureKind.CANCELLED }?.notice() ?: it.error,
            turnPhase = nextPhase,
            promptOutcome = nextPhase.takeIf { phase -> phase.isTerminal },
            openCodeCompactionId = if (nextPhase.isTerminal || nextPhase == AgentRunPhase.IDLE) null else it.openCodeCompactionId,
        )
    }
    executor.cancel?.cancel()
    }
}

internal fun AcpChatBackend.steerImpl(
    id: String,
    text: String,
    onNotSent: (String) -> Unit = {},
    attachments: List<ChatAttachment> = emptyList(),
): Boolean {
    executionUnavailable(id)?.let { message -> change(id) { it.copy(error = message) }; return false }
    val executor = executors[id] ?: return false
    val client = executor.client?.takeIf { it.isOpen } ?: return false
    val session = stateOrNull(id) ?: return false
    if (!session.canSteer || (text.isBlank() && attachments.isEmpty()) || executor.steering?.isActive == true ||
        executor.cancel?.isActive == true || session.elicitations.isNotEmpty() ||
        (session.transcript.provider.id == "agy" && session.approvals.isNotEmpty())) return false
    val turn = executor.turn
    val chain = executor.nativePromptChain
    val user = ChatMessage(conversationId = id, role = MessageRole.USER, content = text,
        attachments = attachments.map { if (it.path.isBlank()) it else it.copy(base64 = null) },
        isSupplement = true, supplementDelivery = SupplementDelivery.SENDING)
    fun resolve(delivery: SupplementDelivery?, rollback: Boolean = false) {
        change(id, persist = true) { it.copy(transcript = it.transcript.resolveSupplement(user.id, delivery, rollback)) }
    }
    var deliveryAttempted = false
    var handedOff = false
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val conversation = session.transcript.conversation
        change(id) { it.copy(canSteer = false, transcript = it.transcript.stageSupplement(user)) }
        try {
            val wireText = if (session.transcript.provider.id == "agy") agyWirePrompt(id, text) else text
            val runtime = if (attachments.isEmpty()) null else runtimeForSession(id)
            val prepared = if (attachments.isEmpty()) null else {
                preparePromptAttachments(id, client, runtime ?: error("此 ACP 会话的原运行环境不可用。"), attachments)
            }
            val content = buildJsonArray {
                if (wireText.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", wireText) })
                if (prepared != null && runtime != null) {
                    addPromptAttachmentBlocks(this, client, runtime, prepared.prepared, prepared.embedded)
                    check(prepared.embedded.none { it?.obj("resource")?.get("blob") != null } ||
                        allowsAgyEmbeddedBlobs(id, client)) { app.getString(R.string.chat_send_changed) }
                }
            }
            check(content.isNotEmpty()) { "请输入消息或选择受支持的附件" }
            if (session.transcript.provider.id != "agy") checkAccount(id, refreshAgy = true)
            if (session.transcript.provider.id == "agy" || !session.transcript.provider.usesManagedAgyAccount) {
                refreshAgentAccount(id, executor, client)
                checkAccount(id)
            }
            executionUnavailable(id)?.let { error(it) }
            check(executors[id] === executor && executor.turn === turn && turn?.isActive == true &&
                executor.cancel?.isActive != true && state(id).generating) { "当前回合已结束，请重新发送" }
            val checkpointStorage = ProjectCheckpoints.storageScope(runtimeForSession(id)?.id ?: "unavailable")
            val checkpointEligible = !AuthPreferences.isRemoteEndpoint() &&
                ProjectCheckpoints.mayCheckpoint(conversation.workspaceUri, checkpointStorage)
            resolve(SupplementDelivery.WAITING_FOR_AGENT)
            if (chain != null) {
                check(executor.nativePromptChain === chain && chain.start(content) { result ->
                    val acknowledged = result?.str("stopReason") == "end_turn" &&
                        (result["error"] == null || result["error"] == JsonNull)
                    resolve(if (acknowledged) null else SupplementDelivery.UNCONFIRMED)
                }) { "当前回合已结束，请重新发送" }
                deliveryAttempted = true
                handedOff = true
            } else {
                deliveryAttempted = true
                val result = client.steer(conversation.sessionId, content)
                when (result.str("outcome")) {
                    "injected" -> {
                        handedOff = true
                        resolve(null)
                    }
                    "promptRequired" -> {
                        deliveryAttempted = false
                        error("当前回合已结束，请重新发送")
                    }
                    else -> error("Agent 未确认追加指令")
                }
            }
            if (checkpointEligible) {
                ProjectCheckpoints.beforeTurnInBackground(conversation.agent, id, conversation.workspaceUri,
                    user.id, text, storage = checkpointStorage)
                change(id, persist = true) { current ->
                    current.copy(transcript = current.transcript.copy(messages = current.transcript.messages.map {
                        if (it.id == user.id) it.copy(checkpointKey = user.id) else it
                    }))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            change(id) { it.copy(error = failure.message ?: "追加指令失败") }
        } finally {
            if (!handedOff) resolve(SupplementDelivery.UNCONFIRMED, rollback = !deliveryAttempted)
            if (executors[id] === executor && executor.turn === turn && turn?.isActive == true) change(id) {
                it.copy(canSteer = executor.cancel?.isActive != true && it.generating &&
                    (chain?.canSteer ?: client.supportsSteeringExtension))
            }
        }
    }
    executor.steering = job
    if (!job.start()) return false
    job.invokeOnCompletion { if (!deliveryAttempted) onNotSent(id) }
    return true
}

/** Use the live negotiated catalogue, not a remembered model/provider assumption. */
internal fun AcpChatBackend.supportsDirectAttachmentImpl(id: String?, mime: String): Boolean {
    val conversationId = id ?: return false
    val client = executors[conversationId]?.client?.takeIf { it.isOpen } ?: return false
    val prompt = client.capabilities.obj("promptCapabilities") ?: return false
    return when {
        mime.startsWith("image/") -> prompt["image"] == JsonPrimitive(true)
        mime.startsWith("audio/") -> prompt["audio"] == JsonPrimitive(true)
        ai.antigem.data.files.AttachedFiles.isInlineTextMime(mime) ->
            prompt["embeddedContext"] == JsonPrimitive(true)
        isEmbeddedBlobMime(mime) -> allowsAgyEmbeddedBlobs(conversationId, client)
        else -> false
    }
}

/** ACP embeddedContext: send user-selected small UTF-8 files as real resources, not synthetic prompts. */
internal fun AcpChatBackend.nativeTextResource(runtime: RuntimeEnvironment, attachment: ChatAttachment, remaining: Int): Pair<JsonObject, Int>? {
    val mime = attachment.mimeType ?: return null
    if (!mime.startsWith("text/") && mime !in setOf("application/json", "application/xml",
            "application/yaml", "application/x-yaml", "application/javascript")) return null
    if (remaining <= 0) return null
    if (attachment.path.isBlank()) {
        val text = ai.antigem.data.files.AttachedFiles.decodeInlineText(attachment) ?: return null
        val size = text.toByteArray(Charsets.UTF_8).size
        if (size > remaining) return null
        return buildJsonObject {
            put("type", "resource")
            put("resource", buildJsonObject {
                put("uri", "attachment://agclio/${android.net.Uri.encode(attachment.id)}/${android.net.Uri.encode(attachment.name)}")
                put("mimeType", mime)
                put("text", text)
            })
        } to size
    }
    val file = readableAttachment(runtime, attachment.path) ?: return null
    if (file.length() > remaining.toLong()) return null
    return runCatching {
        val bytes = file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= remaining)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        require(!text.contains('\u0000'))
        buildJsonObject {
            put("type", "resource")
            put("resource", buildJsonObject {
                put("uri", File(RuntimeEnvironments.projectPathForRuntime(app, runtime, attachment.path)).toURI().toString())
                put("mimeType", mime)
                put("text", text)
            })
        } to bytes.size
    }.getOrNull()
}

internal fun AcpChatBackend.readableAttachment(runtime: RuntimeEnvironment, path: String): File? =
    ai.antigem.data.local.RustPublicServices.sharedReadableFile(path)
        ?: if (runtime.identity.type != RuntimeEnvironmentType.INDEPENDENT_LINUX)
            File(path).takeIf { it.isFile && it.canRead() } else null

/** Native prompt content first; existing shared paths remain the compatibility input. */
internal fun AcpChatBackend.prepareAttachment(
    runtime: RuntimeEnvironment,
    attachment: ChatAttachment,
    capabilities: JsonObject,
    allowEmbeddedBlobs: Boolean,
): ChatAttachment {
    val prompt = capabilities.obj("promptCapabilities")
    val inline = ((attachment.isImage || attachment.mimeType?.startsWith("image/") == true) && prompt?.get("image") == JsonPrimitive(true)) ||
        ((attachment.isAudio || attachment.mimeType?.startsWith("audio/") == true) && prompt?.get("audio") == JsonPrimitive(true))
    if (inline && !attachment.base64.isNullOrBlank()) return attachment
    if (prompt?.get("embeddedContext") == JsonPrimitive(true) &&
        (ai.antigem.data.files.AttachedFiles.decodeInlineText(attachment) != null ||
            (allowEmbeddedBlobs && isEmbeddedBlobMime(attachment.mimeType) && !attachment.base64.isNullOrBlank()))) return attachment
    require(attachment.path.isNotBlank()) { "无法读取附件：${attachment.name}" }
    val file = if (inline) readableAttachment(runtime, attachment.path) else null
    val encoded = if (file != null && file.length() <= 10 * 1024 * 1024)
        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else null
    return attachment.copy(base64 = encoded)
}

/** The current native capability grants cancel only; never prompt/load/resume a child. */
internal suspend fun AcpChatBackend.cancelNativeChildImpl(id: String, childId: String): Unit = withContext(Dispatchers.Main.immediate) {
    val current = stateOrNull(id) ?: error("ACP 会话已关闭")
    check(current.transcript.provider.id == "agy" && current.connected) { "请先连接 AGY 原生会话" }
    val executor = executors[id] ?: error("ACP 会话已关闭")
    val client = executor.client?.takeIf { it.isOpen } ?: error("ACP 连接已断开")
    val projection = executor.subagents ?: error("未收到原生子会话声明")
    checkAccount(id)
    executionUnavailable(id)?.let { error(it) }
    check(!agyAuthBusy(current.transcript.runtimeId) && executors[id] === executor && executor.client === client &&
        executor.subagents === projection && client.isOpen && projection.registry.canCancel(childId)) {
        "当前子会话未声明取消权限"
    }
    // Resolve pending requests before suspending for the transport write.
    // New requests may belong to subsequent work; a confirmed cancelled
    // update handles any requests still pending for this child.
    cancelApprovals(id, childId)
    client.cancel(childId)
    // A successful write is not confirmation that work has stopped.
}

internal fun AcpChatBackend.cancelImpl(id: String, stillOwned: (() -> Boolean)? = null) {
    val executor = executors[id] ?: return
    val current = stateOrNull(id) ?: return
    val turn = executor.turn?.takeIf { it.isActive }
    val nativeAgy = current.transcript.provider.id == "agy"
    val root = current.transcript.conversation.sessionId
    // AGY may still have native background work after a prompt response.
    if (turn == null && (!nativeAgy || !current.connected || root.isBlank() || executor.client?.isOpen != true)) {
        if (current.transcript.unconfirmedSupplementIds.isNotEmpty()) {
            change(id, persist = true) { it.copy(transcript = it.transcript.dropPendingSupplements()) }
        }
        return
    }
    if (executor.cancel?.isActive == true) return
    val cancellation = scope.launch(start = CoroutineStart.LAZY) {
        if (stillOwned?.invoke() == false) return@launch
        retireTeamDeliveries(id, executor)
        change(id, persist = true) {
            it.copy(canSteer = false, openCodeCompactionId = null, transcript = it.transcript.dropPendingSupplements())
        }
        executor.steering?.cancel()
        cancelApprovals(id, root.takeIf { nativeAgy && it.isNotBlank() })
        val client = executor.client
        try {
            if (client != null) {
                client.cancel(root)
                if (turn != null) delay(5_000)
            }
        } catch (cancelled: CancellationException) {
            // The prompt already settled, or the executor was disconnected.
            throw cancelled
        } catch (failure: Exception) {
            if (turn == null && executors[id] === executor) {
                change(id) { it.copy(error = failure.message ?: "ACP 后台取消发送失败") }
            }
            // An active prompt retains the existing connection shutdown fallback.
        }
        if (turn != null && executors[id] === executor && executor.turn === turn && turn.isActive) {
            if (nativeAgy && executor.client?.isOpen == true) {
                // Closing an AGY process would also kill descendants not
                // covered by the native foreground cancellation.
                change(id) { it.copy(error = "已请求 AGY 取消，原生回合尚未结束；仍在等待状态确认。") }
            } else {
                executor.client?.close()
                executor.client = null
                turn.cancel()
            }
        }
    }
    executor.cancel = cancellation
    cancellation.start()
}
