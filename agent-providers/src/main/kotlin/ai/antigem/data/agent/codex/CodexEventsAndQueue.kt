package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.acp.AcpElicitationForm
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.SupplementDelivery
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.codex.CodexChatBackend.*
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.MAX_SHADOWS
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.TITLE_MODEL
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.TITLE_SCHEMA

internal suspend fun CodexChatBackend.followEvents(stream: EventStream) {
    var backoff = 1_000L
    while (kotlinx.coroutines.currentCoroutineContext().isActive) {
        var off = false
        client.eventsOnBinding(if (stream.lastSeq >= 0) stream.lastSeq + 1 else -1, stream.binding).collect { event ->
            when (event) {
                is CodexSocketEvent.Opened -> backoff = 1_000L
                is CodexSocketEvent.Frame -> handleFrame(event.frame, stream)
                is CodexSocketEvent.Closed -> if (controlsDefault(stream.binding)) {
                    if (event.disabled) { _state.value = CodexState.DISABLED; off = true }
                    if (event.outdated) { _state.value = CodexState.OUTDATED; off = true }
                    if (!off && _state.value == CodexState.READY) {
                        if (client.usesRustRuntime() && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null) {
                            _state.value = CodexState.INACTIVE
                            _status.value = _status.value?.copy(error = null)
                        } else {
                            backendScope.launch(worker) { if (_state.value == CodexState.READY) refreshStatus() }
                        }
                    }
                }
            }
        }
        // A foreground return wakes only a retry, never a live socket or app-server.
        if (off) delay(60_000) else {
            val waitingAt = foregroundReconnectRevision.value
            withTimeoutOrNull(backoff) { foregroundReconnectRevision.first { it != waitingAt } }
        }
        backoff = (backoff * 2).coerceAtMost(15_000L)
    }
}

internal fun CodexChatBackend.regenerateImpl(assistantMessageId: String) {
    val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != sid || wantedId != sid) return@launch
        if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
        val turn = transcript.turnOfItem(assistantMessageId)
        // Native revert removes the entire turn, including any user steering messages.
        // Replaying only its initial prompt would silently discard those later inputs.
        if (turn != null && turn.items.values.count { it.type == "userMessage" } > 1) {
            _toasts.tryEmit("此轮包含多条用户输入，暂不能完整重新生成；原历史已保留。")
            return@launch
        }
        val original = turn?.let { transcript.replayPrompt(it) }
        if (turn == null || original == null) { _toasts.tryEmit("此处没有可重试的原生消息"); return@launch }
        val (input, message) = original
        // A history response may omit image payloads. Never roll back and then silently resend an incomplete prompt.
        val imageInputs = input.count { it.obj()?.str("type") in setOf("image", "localImage") }
        if (message.attachments.count { it.isImage && !it.reference && !it.localUri.isNullOrBlank() } > imageInputs ||
            input.any { part ->
                val obj = part.obj()
                when (obj.str("type")) {
                    "image" -> obj.str("url").isNullOrBlank()
                    "localImage" -> obj.str("path").isNullOrBlank()
                    "audio" -> obj.str("url").isNullOrBlank() && obj.str("data").isNullOrBlank()
                    "localAudio" -> obj.str("path").isNullOrBlank()
                    else -> obj == null
                }
            }) {
            _toasts.tryEmit("原生历史未返回完整附件，请编辑消息后重新选择附件。")
            return@launch
        }
        if (!revertTo(sid, turn.id)) return@launch
        reload(sid)
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            if (store.currentConversation.value?.id == sid && attachedId == sid)
                submitMessage(message.content, {}, {}, replayInput = input, replayAttachments = message.attachments)
        }
    }
}

internal fun CodexChatBackend.editMessageImpl(userMessageId: String, onRestored: (String) -> Unit) {
    val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != sid || wantedId != sid) return@launch
        if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
        val turn = transcript.turnOfItem(userMessageId)
        if (turn == null) { _toasts.tryEmit("此消息暂时无法编辑"); return@launch }
        val text = turn.items[userMessageId]?.json?.a("content").orEmpty().mapNotNull { it.obj() }
            .filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
            .ifBlank { transcript.promptOf(turn).orEmpty() }
        if (!revertTo(sid, turn.id)) return@launch
        reload(sid)
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            if (store.currentConversation.value?.id == sid && attachedId == sid) onRestored(text)
        }
    }
}

internal suspend fun CodexChatBackend.revertTo(sid: String, turnId: String) : Boolean {
    val r = client.rpc("thread/revert", buildJsonObject { put("threadId", sid); put("beforeTurnId", turnId) })
    r.onFailure { _toasts.tryEmit("无法在聊天中回退：${it.message}") }
    return r.isSuccess
}

internal fun CodexChatBackend.replyCommandDecisionImpl(key: String, decision: JsonElement) {
    backendScope.launch(worker) {
        val p = pendingAll[key] ?: return@launch
        if (p.commandDecisions == null) return@launch
        answer(p, buildJsonObject { put("decision", decision) })
    }
}

internal fun CodexChatBackend.approveImpl(key: String, always: Boolean) {
    backendScope.launch(worker) {
        val p = pendingAll[key] ?: return@launch
        val result: JsonElement = when (p.method) {
            "item/permissions/requestApproval" -> buildJsonObject {
                put("permissions", p.params.o("permissions") ?: JsonObject(emptyMap()))
                put("scope", if (always) "session" else "turn")
            }
            "mcpServer/elicitation/request" -> {
                _toasts.tryEmit("请在原生表单中完成回答。")
                return@launch
            }
            "applyPatchApproval", "execCommandApproval" -> buildJsonObject { put("decision", if (always) "approved_for_session" else "approved") }
            else -> buildJsonObject { put("decision", if (always) "acceptForSession" else "accept") }
        }
        answer(p, result)
    }
}

internal fun CodexChatBackend.approveRuleImpl(key: String) {
    backendScope.launch(worker) {
        val p = pendingAll[key] ?: return@launch
        val rule = p.params.a("proposedExecpolicyAmendment") ?: return@launch
        answer(p, buildJsonObject {
            put("decision", buildJsonObject { put("acceptWithExecpolicyAmendment", buildJsonObject { put("execpolicy_amendment", rule) }) })
        })
    }
}

internal fun CodexChatBackend.denyImpl(key: String, feedback: String?) {
    backendScope.launch(worker) {
        val p = pendingAll[key] ?: return@launch
        val result: JsonElement = when (p.method) {
            "item/permissions/requestApproval" -> buildJsonObject { put("permissions", JsonObject(emptyMap())); put("scope", "turn") }
            "mcpServer/elicitation/request" -> buildJsonObject { put("action", "decline"); put("content", JsonNull); put("_meta", JsonNull) }
            "applyPatchApproval", "execCommandApproval" -> buildJsonObject { put("decision", "denied") }
            else -> buildJsonObject { put("decision", "decline") }
        }
        if (!answer(p, result) || p.isElicitation) return@launch
        val note = feedback?.trim().orEmpty()
        val tid = p.threadId ?: return@launch
        if (note.isNotBlank() && p.turnId != null) {
            client.rpc("turn/steer", buildJsonObject {
                put("threadId", tid); put("expectedTurnId", p.turnId); put("input", JsonArray(listOf(textInput(note))))
            }).onFailure { _toasts.tryEmit("Codex 没有收到你的备注：${it.message}") }
        }
    }
}

internal fun CodexChatBackend.replyElicitationImpl(key: String, action: String, content: JsonObject?) {
    backendScope.launch(worker) {
        val p = pendingAll[key]?.takeIf { it.isElicitation } ?: return@launch
        val result = codexElicitationResponse(p.params, action, content) ?: run {
            _toasts.tryEmit("表单内容与 Codex 原生请求不匹配。")
            return@launch
        }
        answer(p, result)
    }
}

internal suspend fun CodexChatBackend.answer(p: CodexPending, result: JsonElement) : Boolean {
    if (pendingAll[p.key] !== p || p.key in _answeringRequests.value) return false
    val decisions = p.commandDecisions
    val decision = (result as? JsonObject)?.get("decision")
    if (decisions != null && (decision == null || decision !in decisions)) {
        _toasts.tryEmit("Codex 未提供此审批操作，请使用原生请求中的选项。")
        return false
    }
    _answeringRequests.value += p.key
    try {
        val r = client.reply(p.key, result, p.binding)
        if (r.isSuccess) {
            pendingAll.remove(p.key)
            emitNow()
            return true
        }
        val failure = r.exceptionOrNull()
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        // Never resend an ambiguous approval: the other client or the server may have resolved it.
        val stream = eventStreams[p.binding]
        val seq = stream?.lastSeq
        val generation = stream?.generation
        val snapshot = client.pendingRequests(p.binding)
        if (stream != null && eventStreams[p.binding] === stream &&
            seq == stream.lastSeq && generation == stream.generation && snapshot.isSuccess) {
            pendingAll.values.removeAll { it.binding === p.binding }
            snapshot.getOrThrow().forEach { request ->
                val key = request.str("key") ?: return@forEach
                pendingAll[key] = pendingOf(key, request.str("method").orEmpty(),
                    request.o("params") ?: JsonObject(emptyMap()), p.binding)
            }
            emitNow()
        }
        _toasts.tryEmit(if (snapshot.isSuccess && pendingAll[p.key] == null)
            "请求已不在待处理列表，可能已由其他客户端处理。"
            else "回复结果未确认，请检查请求状态后再操作：${failure?.message.orEmpty()}")
        return false
    } finally {
        _answeringRequests.value -= p.key
    }
}

internal fun CodexChatBackend.pendingForTool(toolCallId: String, action: (String) -> Unit) {
    backendScope.launch(worker) {
        pendingAll.values.firstOrNull { it.itemId != null && CodexTranscript.safeId(it.itemId) == toolCallId }?.let { action(it.key) }
    }
}

internal fun CodexChatBackend.submitChoicesImpl(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) {
    backendScope.launch(worker) {
        val p = pendingAll.values.firstOrNull { it.isQuestion && CodexTranscript.questionToolId(it.key) == toolCall.id } ?: return@launch
        val nativeIds = p.params.a("questions").orEmpty().mapNotNull { it.obj()?.str("id") }
        val questions = toolCall.questionnaire?.questions.orEmpty()
        if (questions.map { it.id } != nativeIds) return@launch
        val answers = codexQuestionAnswers(questions, responses) ?: return@launch
        answer(p, buildJsonObject { put("answers", answers) })
    }
}

internal fun CodexChatBackend.cancelChoicesImpl(toolCall: ToolCall) {
    backendScope.launch(worker) {
        val p = pendingAll.values.firstOrNull { it.isQuestion && CodexTranscript.questionToolId(it.key) == toolCall.id } ?: return@launch
        answer(p, buildJsonObject { put("answers", JsonObject(emptyMap())) })
    }
}

internal suspend fun CodexChatBackend.readNativeQueue(threadId: String, capturedBinding: RustCodexRuntime.Binding? = null) : Result<List<JsonObject>> = runCatching {
    val binding = capturedBinding ?: client.captureLocalBinding(threadId)
    val entries = mutableListOf<JsonObject>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = client.rpc("thread/queue/list", buildJsonObject {
            put("threadId", threadId)
            cursor?.let { put("cursor", it) }
        }, binding = binding).getOrThrow().obj() ?: error("Codex 未返回队列。")
        entries += page.a("data").orEmpty().mapNotNull { it.obj() }
        cursor = page.str("nextCursor")
        check(cursor == null || cursors.add(cursor)) { "Codex 队列分页未推进。" }
    } while (cursor != null)
    entries
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.refreshQueue(threadId: String, binding: RustCodexRuntime.Binding? = null) {
    val sequence = ++queueReadSequence
    val entries = readNativeQueue(threadId, binding).getOrNull() ?: return
    if (sequence != queueReadSequence || attachedId != threadId || wantedId != threadId) return
    if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return
    val clientIds = entries.mapNotNull { q ->
        val id = q.str("id") ?: return@mapNotNull null
        id to (q.str("clientUserMessageId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null)
    }.toMap()
    queueClientIds = threadId to clientIds
    _queuedMessages.value = entries.mapNotNull { q ->
        val id = q.str("id") ?: return@mapNotNull null
        val parts = q.a("input").orEmpty().mapNotNull { it.obj() }
        QueuedMessage(
            id = id,
            text = parts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() },
            attachmentCount = parts.count { it.str("type") != "text" }
        )
    }
    if (transcript.reconcileRequeuedSupplements(clientIds.values.toSet())) emitNow()
}

internal fun CodexChatBackend.sendQueuedNowImpl(id: String) {
    val tid = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }?.id ?: return
    val expectedHost = AuthPreferences.currentBridgeHttpUrl
    val expectedLocal = RustCodexRuntime.managesLocal(application)
    backendScope.launch(worker) {
        if (attachedId != tid || wantedId != tid) return@launch
        val entry = _queuedMessages.value.singleOrNull { it.id == id } ?: return@launch
        val turnId = transcript.activeTurnId
        if (turnId == null) {
            client.rpc("thread/queue/start", buildJsonObject { put("threadId", tid); put("queuedSubmissionId", id) })
                .onFailure { _toasts.tryEmit("Codex 未确认立即发送：${it.message}") }
            refreshQueue(tid)
            return@launch
        }
        val target = transcript
        val clientId = queueClientIds?.takeIf { it.first == tid }?.second?.get(id)
        if (clientId == null) {
            _toasts.tryEmit("未确认待发送消息的原生标识，请查看最新队列。")
            refreshQueue(tid)
            return@launch
        }
        if (target.hasLocalSupplement(clientId)) return@launch
        target.addLocalPrompt(clientId, entry.text,
            List(entry.attachmentCount) { "attachment" }, startsTurn = false)
        emitNow()

        fun updateDelivery(delivery: SupplementDelivery) {
            target.updateLocalSupplement(clientId, delivery)
            if (transcript === target) emitNow()
        }
        fun removePreview() {
            target.removeLocalSupplement(clientId)
            if (transcript === target) emitNow()
        }
        val binding = try {
            client.captureLocalBinding(tid)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            removePreview()
            throw cancelled
        } catch (error: Exception) {
            removePreview()
            _toasts.tryEmit("无法连接此 Codex 会话，原消息未移动：${error.message}")
            return@launch
        }
        fun sameService(): Boolean = if (binding != null) {
            expectedLocal && RustCodexRuntime.isActiveBinding(application, binding)
        } else !expectedLocal && !RustCodexRuntime.managesLocal(application) && AuthPreferences.currentBridgeHttpUrl == expectedHost
        fun sameTurn(): Boolean =
            transcript === target && attachedId == tid && wantedId == tid && target.activeTurnId == turnId && sameService()

        val item = readNativeQueue(tid, binding).getOrElse {
            removePreview()
            _toasts.tryEmit("无法读取待发送消息：${it.message}")
            return@launch
        }.firstOrNull { it.str("id") == id && it.str("clientUserMessageId") == clientId }
        val input = item.a("input")
        if (item == null || input == null || input.isEmpty() || !sameTurn() || !target.hasLocalSupplement(clientId)) {
            if (sameService()) refreshQueue(tid, binding)
            removePreview()
            _toasts.tryEmit("待发送消息或当前轮次已变化，未移动队列消息。")
            return@launch
        }
        val nativeParts = input.mapNotNull { it.obj() }
        target.updateLocalSupplement(
            clientId, SupplementDelivery.SENDING,
            text = nativeParts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() },
            attachmentNames = nativeParts.filter { it.str("type") != "text" }.map { part ->
                part.str("path")?.substringAfterLast('/') ?: part.str("name") ?: "attachment"
            },
            images = codexImageAttachments("queue_$clientId", nativeParts)
        )
        emitNow()
        var settled = false
        try {
            val removed = client.rpc("thread/queue/delete", buildJsonObject {
                put("threadId", tid); put("queuedSubmissionId", id)
            }, binding = binding)
            if (removed.getOrNull().obj().str("deleted") != "true") {
                if (removed.isSuccess) {
                    if (sameService()) refreshQueue(tid, binding)
                    removePreview()
                } else updateDelivery(SupplementDelivery.UNCONFIRMED)
                _toasts.tryEmit("未确认移出队列，请核对消息状态。")
                settled = true
                return@launch
            }

            // A confirmed deletion owns this input. On a definite rejection restore it once
            // to the same native queue; a transport failure is not proof of rejection.
            val result = if (sameService() && target.activeTurnId == turnId) {
                client.rpc("turn/steer", buildJsonObject {
                    put("threadId", tid); put("expectedTurnId", turnId); put("input", input)
                    put("clientUserMessageId", clientId)
                    item["responsesapiClientMetadata"]?.let { put("responsesapiClientMetadata", it) }
                }, binding = binding)
            } else null
            val error = result?.exceptionOrNull()
            when {
                result?.isSuccess == true -> updateDelivery(SupplementDelivery.WAITING_FOR_AGENT)
                sameService() && (result == null || (error is CodexRpcException && !error.outcomeUnknown)) -> {
                    val restored = client.rpc("thread/queue/add", buildJsonObject {
                        put("threadId", tid); put("input", input); put("clientUserMessageId", clientId)
                        item["responsesapiClientMetadata"]?.let { put("responsesapiClientMetadata", it) }
                    }, binding = binding)
                    if (restored.isSuccess) {
                        updateDelivery(SupplementDelivery.REQUEUED)
                        _toasts.tryEmit("未能补充到当前轮次，已重新加入 Codex 队列。")
                    } else updateDelivery(SupplementDelivery.UNCONFIRMED)
                }
                else -> {
                    updateDelivery(SupplementDelivery.UNCONFIRMED)
                    _toasts.tryEmit("补充消息接收结果尚未确认，请查看对话，不要重复发送。")
                }
            }
            settled = true
        } finally {
            if (!settled) updateDelivery(SupplementDelivery.UNCONFIRMED)
            if (sameService() && attachedId == tid && wantedId == tid) refreshQueue(tid, binding)
        }
    }
}

internal fun CodexChatBackend.deleteQueuedImpl(id: String) {
    val tid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != tid || wantedId != tid || _queuedMessages.value.none { it.id == id }) return@launch
        client.rpc("thread/queue/delete", buildJsonObject { put("threadId", tid); put("queuedSubmissionId", id) })
            .onFailure { _toasts.tryEmit("无法移除消息：${it.message}") }
        refreshQueue(tid)
    }
}

internal fun CodexChatBackend.threadOnBinding(id: String, binding: RustCodexRuntime.Binding?) : Boolean =
    binding == null || client.runtimeIdForThread(id) == binding.runtime.identity.id

internal suspend fun CodexChatBackend.handleFrame(f: JsonObject, stream: EventStream) {
    val binding = stream.binding
    when (f.str("type")) {
        "bridge_state" -> {
            val st = f.o("state")
            pendingAll.values.removeAll { it.binding === binding }
            st.a("pending").orEmpty().mapNotNull { it.obj() }.forEach { r ->
                val key = r.str("key") ?: return@forEach
                pendingAll[key] = pendingOf(key, r.str("method").orEmpty(), r.o("params") ?: JsonObject(emptyMap()), binding)
            }
            val next = st.long("next_seq") ?: 0L
            stream.snapshotNextSeq = next
            val bufStart = st.long("buffer_start") ?: 0L
            when (f.str("event")) {
                "attached" -> {
                    st.o("login_completion")?.let { completion ->
                        completion.str("loginId")?.let { completeLogin(it, completion, binding) }
                    }
                    // A reconnect restores an in-progress native attempt instead
                    // of requiring a second login. Older remote bridges omit this field.
                    if (st?.containsKey("login_start") == true) {
                        val native = nativeLogin(st.o("login_start"), binding)
                        val origin = binding?.runtime?.id ?: defaultAccountScope()
                        if (native != null) {
                            loginAttempts[binding] = native
                        } else if (origin !in startingLogin) {
                            loginAttempts.remove(binding)
                        }
                        publishLogin()
                    }
                    val generation = st.long("generation")
                    val changed = stream.generation != null && generation != null && stream.generation != generation
                    val since = stream.lastSeq + 1
                    val missed = stream.lastSeq >= 0 && (bufStart > since || next < since)
                    stream.generation = generation
                    // On an intact reconnect the bridge replays frames from
                    // since. Do not advance past them before they are applied.
                    // On a new process or missing buffer, reload native history
                    // and skip the obsolete replay prefix instead.
                    val needsNativeRefresh = stream.lastSeq < 0 || changed || missed
                    if (needsNativeRefresh) {
                        stream.lastSeq = next - 1
                        if (changed || missed) {
                            running.removeAll { threadOnBinding(it, binding) }
                            conversationCatalog.publish()
                            resync(binding)
                        }
                        scheduleHistoryRefresh(binding)
                    }
                    if (controlsDefault(binding)) {
                        if (needsNativeRefresh || _state.value != CodexState.READY) {
                            backendScope.launch { refreshStatus() }
                        }
                    } else if (needsNativeRefresh && binding != null) {
                        store.currentConversation.value?.takeIf {
                            it.agent == AgentKind.CODEX && nativeRuntimeId(it.id) == binding.runtime.id
                        }?.let { conversation ->
                            backendScope.launch { refreshFocusedNativeAccount(conversation.id) }
                        }
                    }
                }
                "exited" -> {
                    if (loginAttempts.remove(binding) != null) {
                        if (controlsDefault(binding)) _toasts.tryEmit("Codex 登录服务已停止，请重新登录。")
                        publishLogin()
                    }
                    // every running turn ended with the process
                    running.removeAll { threadOnBinding(it, binding) }
                    conversationCatalog.publish()
                    if (attachedId?.let { threadOnBinding(it, binding) } == true) _notice.value = null
                    resync(binding)
                    f.str("error")?.takeIf { it.isNotBlank() }?.let { _toasts.tryEmit("Codex 已停止：${it.take(160)}") }
                }
            }
            emitNow()
        }
        "bridge_line" -> {
            val seq = f.long("seq")
            if (seq != null) {
                if (seq <= stream.lastSeq) return
                if (stream.lastSeq >= 0 && seq > stream.lastSeq + 1) {
                    stream.lastSeq = seq
                    resync(binding)
                    return
                }
                stream.lastSeq = seq
            }
            val d = f.o("data") ?: return
            val method = d.str("method") ?: return
            val params = d.o("params") ?: JsonObject(emptyMap())
            val key = f.str("key")
            // Older approval events are represented by the authoritative
            // attached snapshot. Replaying them would transiently resurrect
            // a resolved request or overwrite a newer approval state.
            if (seq != null && seq < stream.snapshotNextSeq &&
                (d.containsKey("id") || method == "serverRequest/resolved")) return
            if (d.containsKey("id") && key != null) {
                val p = pendingOf(key, method, params, binding)
                pendingAll[key] = p
                if (p.threadId == attachedId) emitNow()
            } else {
                handleNotification(method, params, key, binding)
            }
        }
    }
}

internal fun CodexChatBackend.pendingOf(key: String, method: String, params: JsonObject, binding: RustCodexRuntime.Binding?) = CodexPending(
    key = key, method = method, params = params,
    threadId = params.str("threadId") ?: params.str("conversationId"),
    turnId = params.str("turnId"),
    itemId = params.str("itemId") ?: params.str("callId"),
    binding = binding,
)

internal suspend fun CodexChatBackend.handleNotification(method: String, p: JsonObject, key: String?, binding: RustCodexRuntime.Binding?) {
    val tid = p.str("threadId") ?: p.o("thread").str("id")
    if (tid != null) {
        client.rememberThreadBinding(tid, binding)
        if (!threadOnBinding(tid, binding)) return
    }
    if (tid != null && method == "item/completed" && p.o("item").str("type") == "contextCompaction") {
        ai.antigem.data.context.GlobalContext.forget(tid)
        ai.antigem.data.memory.AgentMemory.resendAfterCompaction(tid)
    }
    observeNativeChildEvent(method, p, tid)
    // a hidden thread that only makes a title: its reply is the title, nothing of it shows anywhere
    if (tid != null && titleRuns.containsKey(tid)) {
        if (method == "item/completed" && p.o("item").str("type") == "agentMessage") p.o("item").str("text")?.let { titleAnswers[tid] = it }
        if (method == "turn/completed") titleRuns[tid]?.complete(titleAnswers.remove(tid))
        return
    }
    when (method) {
        "serverRequest/resolved" -> if (key != null) {
            val resolved = pendingAll.remove(key)
            if (resolved != null && (resolved.threadId == attachedId || tid == attachedId)) emitNow()
        }
        "thread/status/changed" -> if (tid != null) {
            val statusType = p.o("status").str("type")
            val active = statusType == "active"
            if (if (active) running.add(tid) else running.remove(tid)) conversationCatalog.publish()
            val reconnecting = _notice.value?.startsWith("Reconnecting", ignoreCase = true) == true
            if (!active && tid == attachedId && statusType in setOf("idle", "systemError", "notLoaded") &&
                (transcript.isTurnActive || transcript.isCompacting || _isStreaming.value || reconnecting)) {
                transcript.settleAll()
                if (reconnecting) _notice.value = null
                messagePublisher.schedule()
            }
        }
        "thread/started", "thread/deleted" -> scheduleHistoryRefresh(binding)
        "thread/archived", "thread/unarchived" -> {
            if (tid == null || !conversationCatalog.archive(tid, method == "thread/archived")) scheduleHistoryRefresh(binding)
        }
        "skills/changed" -> {
            val focused = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }
            if (focused == null) {
                if (controlsDefault(binding)) refreshSkills(force = false)
            } else if (binding == null && controlsDefault(null) ||
                binding != null && modelCatalogScope() == binding.runtime.id) {
                refreshSkills(force = false)
            }
        }
        "thread/goal/updated" -> if (tid != null) parseGoal(p.o("goal"))?.let { publishGoal(tid, it) }
        "thread/goal/cleared" -> if (tid != null) publishGoal(tid, null)
        "thread/settings/updated" -> if (tid != null) {
            val settings = p.o("threadSettings")
            rememberCodexSessionControls(tid, settings, binding)
            observeThreadControls(tid, settings)
            recordSessionSettings(tid, settings, fromSettings = true, binding = binding)
        }
        "thread/name/updated" -> if (tid != null) p.str("threadName")?.let { conversationCatalog.rename(tid, it) }
        "account/rateLimits/updated" -> limitsOf(p.o("rateLimits"))?.let { limits ->
            pendingRateLimits = limits to binding
            rateLimitsPublisher.schedule()
        }
        "account/updated" -> {
            if (controlsDefault(binding)) {
                val origin = defaultAccountScope()
                _rateLimits.value = null
                backendScope.launch { refreshAccountOn(binding, origin) }
            }
            val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id
            if (!controlsDefault(binding) && id != null && binding != null && nativeRuntimeId(id) == binding.runtime.id) {
                backendScope.launch { refreshFocusedNativeAccount(id) }
            }
        }
        "account/login/completed" -> p.str("loginId")?.let { completeLogin(it, p, binding) }
        "mcpServer/oauthLogin/completed" -> {
            val origin = binding?.runtime?.id ?: defaultAccountScope().takeIf { controlsDefault(null) }
            origin?.let { _mcpAuthEvents.tryEmit(it) }
        }
        "thread/queue/changed" -> if (tid != null && tid == attachedId) {
            // A native queue invalidation must not hold up subsequent stream frames.
            queueRefreshJob?.cancel()
            queueRefreshJob = backendScope.launch(worker) {
                if (attachedId == tid && wantedId == tid) refreshQueue(tid, binding)
            }
        }
        "model/rerouted" -> if (tid == attachedId) _toasts.tryEmit("Codex 已从 ${p.str("fromModel")} 切换到 ${p.str("toModel")}")
    }
    if (tid != null && tid != attachedId) {
        // a reply running in a chat that is not on screen: keep its live copy current
        if (method == "turn/started" && tid in sentTo && shadows.size < MAX_SHADOWS) shadows.getOrPut(tid) { CodexTranscript(tid, application) }
        shadows[tid]?.let { sh ->
            sh.apply(method, p)
            val idle = method == "thread/status/changed" && p.o("status").str("type") != "active"
            if (method == "turn/completed" || idle) shadows.remove(tid)
        }
        return
    }
    if (tid == null) return
    when (method) {
        "turn/started" -> { turnStartedAt = System.nanoTime(); _notice.value = null }
        "error" -> if (p.str("willRetry") == "true") {
            _notice.value = "Reconnecting… ${p.o("error").str("message").orEmpty().take(140)}"
            messagePublisher.schedule()
        } else if (_notice.value != null) {
            _notice.value = null
            messagePublisher.schedule()
        }
        "model/safetyBuffering/updated",
        "item/mcpToolCall/progress",
        "turn/diff/updated",
        "hook/started",
        "hook/completed",
        "item/autoApprovalReview/started",
        "item/autoApprovalReview/completed",
        "modelProvider/authRecoveryStarted",
        "modelProvider/authRecoveryCompleted" -> {
            if (transcript.apply(method, p)) messagePublisher.schedule()
            return
        }
    }
    val changed = transcript.apply(method, p)
    if (method == "turn/completed") {
        _notice.value = null
        emitNow()
        requestTitleOnce(tid)
        onTurnFinished()
        // Native rate-limit events update the observed account. Only recover a missing snapshot.
        if (controlsDefault(binding) && _rateLimits.value == null) refreshRateLimitsSoon(binding)
        // Reconcile the finished native turn, not the full transcript.
        val id = tid
        val finishedTurn = p.o("turn").str("id")
        val started = turnStartedAt
        backendScope.launch(worker) {
            delay(500) // Native storage can settle after the completion notification.
            if (attachedId != id || transcript.isTurnActive || turnStartedAt != started ||
                !reload(id, completedTurnId = finishedTurn).catalogUpdated)
                scheduleHistoryRefresh(binding)
        }
        return
    }
    if (changed) messagePublisher.schedule()
}

/**
 * Codex's app-server never names a chat: its own terminal app does, after the first message, by running one turn in
 * a hidden read-only thread (its small title model at low effort when the plan has it) and saving the answer with
 * `thread/name/set`. The same here, once, after the first reply of a new chat. The hidden thread gets no chat
 * history: only the title instructions and the first message (plus the tool text every Codex thread carries).
 */
internal fun CodexChatBackend.requestTitleOnce(threadId: String) {
    if (threadId !in created) return
    val prompts = transcript.prompts()
    if (prompts.size != 1 || !titleAsked.add(threadId)) return
    val titleLanguage = ai.antigem.data.agent.resolveAppTitleLanguage(application)
    val subject = ai.antigem.data.agent.titleSubject(prompts.first(), titleLanguage)
    if (subject.isBlank()) return
    val fallbackModel = _conversations.value.firstOrNull { it.id == threadId }?.modelId.orEmpty()
    backendScope.launch {
        // like Codex's own app: no MCP servers for the hidden thread (nothing to start, nothing it could call)
        val binding = try { client.captureLocalBinding(threadId) } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { return@launch }
        val models = client.rpc("model/list", buildJsonObject { put("limit", 100) }, binding = binding)
            .getOrNull().obj().a("data").orEmpty().mapNotNull { it.obj().str("id") }
        val model = if (TITLE_MODEL in models) TITLE_MODEL else fallbackModel
        val mcp = configuredMcpServers(binding).getOrDefault(JsonObject(emptyMap())).keys
        val temp = client.rpc("thread/start", buildJsonObject {
            if (model.isNotBlank()) put("model", model)
            put("sandbox", "read-only")
            put("approvalPolicy", "never")
            put("ephemeral", true)
            // as small as app-server allows (measured ~8.3k input tokens instead of ~12k): no environments, extra
            // tools or workspace roots (like Codex's own app), and a one-line base prompt instead of the coding one
            put("environments", JsonArray(emptyList()))
            put("dynamicTools", JsonArray(emptyList()))
            put("runtimeWorkspaceRoots", JsonArray(emptyList()))
            put("selectedCapabilityRoots", JsonArray(emptyList()))
            put(
                "baseInstructions",
                if (titleLanguage == ai.antigem.data.agent.AppTitleLanguage.ZH_HANS) {
                    "You write short titles for chats in Simplified Chinese. Follow the user's instructions exactly."
                } else {
                    "You write short titles for chats in English. Follow the user's instructions exactly."
                }
            )
            if (mcp.isNotEmpty()) put("config", buildJsonObject {
                put("mcp_servers", buildJsonObject { mcp.forEach { name -> put(name, buildJsonObject { put("enabled", false) }) } })
            })
        }, binding = binding).getOrNull().obj().o("thread").str("id") ?: return@launch
        val done = kotlinx.coroutines.CompletableDeferred<String?>()
        titleRuns[temp] = done
        try {
            val prompt = titlePrompt(subject, titleLanguage)
            val started = client.rpc("turn/start", buildJsonObject {
                put("threadId", temp)
                put("input", JsonArray(listOf(textInput(prompt))))
                put("outputSchema", TITLE_SCHEMA)
                if (model == TITLE_MODEL) put("effort", "low")
            }, binding = binding)
            if (started.isFailure) return@launch
            val answer = kotlinx.coroutines.withTimeoutOrNull(90_000) { done.await() } ?: return@launch
            val title = runCatching { CodexJson.parseToJsonElement(answer).obj().str("title") }.getOrNull()
                ?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it).trim().take(60) }
                ?.takeIf { it.isNotBlank() } ?: return@launch
            client.rpc("thread/name/set", buildJsonObject { put("threadId", threadId); put("name", title) }, binding = binding)
                .onSuccess { backendScope.launch(worker) { conversationCatalog.rename(threadId, title) } }
        } finally {
            titleRuns.remove(temp)
            titleAnswers.remove(temp)
            client.rpc("thread/unsubscribe", buildJsonObject { put("threadId", temp) }, binding = binding)
        }
    }
}

/** Codex title instructions aligned to the app's configured language, at most 960 bytes in all. */
internal fun CodexChatBackend.titlePrompt(
    subject: String,
    language: ai.antigem.data.agent.AppTitleLanguage = ai.antigem.data.agent.resolveAppTitleLanguage(application),
): String = ai.antigem.data.agent.buildCodexTitlePrompt(subject, language)

/** Everything that may have been missed while the event stream was down (on [worker]). */
internal suspend fun CodexChatBackend.resync(binding: RustCodexRuntime.Binding?) {
    scheduleHistoryRefresh(binding)
    val id = attachedId?.takeIf { threadOnBinding(it, binding) } ?: return
    _notice.value = null
    effectivePermissionJob?.cancel(); effectivePermissionJob = null
    _effectivePermission.value = null
    sessionPermissionChoices.remove(id)
    requestedPermission.value = "inherit"
    nativeChildParents.clear()
    invalidateNativeChildren(wantedId)
    if (id in created) reload(id)
}

internal fun CodexChatBackend.scheduleHistoryRefresh(binding: RustCodexRuntime.Binding?) {
    if (loopJob?.isActive == true) historyRefreshQueue.schedule(binding)
}

internal fun CodexChatBackend.scheduleRefresh() = historyPublisher.schedule()

internal fun CodexChatBackend.flushRateLimits() {
    val pending = pendingRateLimits ?: return
    pendingRateLimits = null
    val (limits, binding) = pending
    if (controlsDefault(binding)) _rateLimits.value = limits
    val current = _focusedNativeAccount.value
    if (current != null && binding != null &&
        RustCodexRuntime.isActiveBinding(application, binding) &&
        nativeRuntimeId(current.first) == binding.runtime.id) {
        _focusedNativeAccount.compareAndSet(current, current.first to current.second.copy(limits = limits))
    }
}

internal fun CodexChatBackend.emitSlowTelemetryNow(id: String? = attachedId) {
    val resolvedId = id ?: return
    if (wantedId != null && wantedId != resolvedId) return
    if (loadingHistory === historyFocus) return
    lastSlowTelemetryAtMs = System.currentTimeMillis()
    _contextState.value = transcript.buildContextWindowState()
    _sessionUsage.value = transcript.buildSessionUsageSummary(resolvedId)
}

internal fun CodexChatBackend.emitNowImpl(forceSlowTelemetry: Boolean = true) {
    val id = attachedId ?: return
    // a chat opened before the one now wanted: nothing of it goes on screen
    if (wantedId != null && wantedId != id) return
    if (loadingHistory === historyFocus) return
    val mine = pendingAll.values.filter { it.threadId == id }
    val awaiting = mine.filter { !it.isQuestion }.mapNotNull { it.itemId }.toSet()
    val question = mine.firstOrNull { it.isQuestion }?.let { q ->
        CodexTranscript.Question(q.key, q.turnId, q.params.a("questions").orEmpty().mapNotNull { it.obj() },
            isBlocking = q.params["isBlocking"] != JsonPrimitive(false))
    }
    _messages.value = transcript.toChatMessages(id, awaiting, question)
    _pendingApprovals.value = mine.filter { !it.isQuestion }
    val turnActive = transcript.isTurnActive
    if (!turnActive && !transcript.isCompacting &&
        _notice.value?.startsWith("Reconnecting", ignoreCase = true) == true) {
        _notice.value = null
    }
    _isStreaming.value = turnActive
    _lastPlan.value = if (turnActive) null else transcript.lastPlan
    _runState.value = transcript.buildRunSnapshot(id, awaiting, question, _notice.value)
    val nowMs = System.currentTimeMillis()
    if (forceSlowTelemetry || !turnActive || nowMs - lastSlowTelemetryAtMs >= 200L) {
        slowTelemetryPublisher.cancel()
        emitSlowTelemetryNow(id)
    } else {
        slowTelemetryPublisher.schedule()
    }
}

/** The common questionnaire preserves Codex's native IDs and response order. */
internal fun codexQuestionAnswers(
    questions: List<ai.antigem.domain.model.ChoiceQuestion>,
    responses: List<AskQuestionResponseItemDto>,
): JsonObject? {
    if (questions.size != responses.size || questions.zip(responses).any { (q, r) -> q.prompt != r.question })
        return null
    return buildJsonObject {
        questions.zip(responses).forEach { (q, r) ->
            val values = if (r.skipped == true) emptyList() else
                r.selectedOptionIds.orEmpty() + listOfNotNull(r.writeInResponse?.trim()?.takeIf { it.isNotBlank() }
                    ?.let { "user_note: $it" })
            // The native manual response includes every question, including unanswered ones.
            // An explicit skip-all (including automatic resolution) sends an empty map.
            if (!responses.all { it.skipped == true })
                put(q.id, buildJsonObject { put("answers", JsonArray(values.map { JsonPrimitive(it) })) })
        }
    }
}

/** Standard MCP form mode uses the same flat typed schema as ACP. */
internal fun codexElicitationResponse(params: JsonObject, action: String, content: JsonObject?): JsonObject? {
    if (action !in setOf("accept", "decline", "cancel")) return null
    if (action == "accept" && (content == null || AcpElicitationForm.parse(params)?.accepts(content) != true)) return null
    return buildJsonObject {
        put("action", action)
        put("content", if (action == "accept") content ?: JsonNull else JsonNull)
        put("_meta", JsonNull)
    }
}
