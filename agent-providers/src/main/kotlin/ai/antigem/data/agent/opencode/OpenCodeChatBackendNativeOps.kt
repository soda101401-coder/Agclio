package ai.antigem.data.agent.opencode

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.ComponentTasks
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MetricValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.*
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.Companion.newId

internal fun OpenCodeChatBackend.publishQueuedMessages() {
    val activeId = attachedId ?: store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id
    if (activeId == null) {
        _queuedMessages.value = emptyList()
        return
    }
    val state = _nativeInbox.value
    val serverItems = if (state.sessionId == activeId) {
        state.items.map { item ->
            val isUser = item.type == "user"
            val enabled = isUser && !state.unavailable && state.busyId == null
            ai.antigem.domain.model.QueuedMessage(
                id = item.id,
                text = item.text.ifBlank {
                    when (item.type) {
                        "compaction" -> "上下文压缩"
                        "move" -> "工作区移动"
                        "synthetic" -> "后台通知"
                        else -> "待处理内容"
                    }
                },
                canSendNow = enabled && item.delivery == "queue",
                canDelete = enabled,
                isPending = state.busyId == item.id,
                interruptsCurrentTurn = false,
                delivery = openCodeInboxDelivery(isUser, item.delivery, state.unavailable)
            )
        }
    } else emptyList()
    val serverIds = serverItems.mapTo(HashSet()) { it.id }
    val localPending = _pendingQueued.value
        ?.takeIf { it.first == activeId }
        ?.second
        ?.filter { it.id !in serverIds }
        .orEmpty()
    val queued = serverItems + localPending
    if (transcript.sessionId == activeId) {
        _queuedMessages.value = queued.filterNot { transcript.inboxTracker.isDelivered(it.id) }
        if (transcript.inboxTracker.show(_queuedMessages.value.mapTo(HashSet()) { it.id })) {
            messagePublisher.schedule()
        }
    } else _queuedMessages.value = queued
}

internal fun OpenCodeChatBackend.addPendingQueued(sessionId: String, id: String, text: String, attachmentCount: Int) {
    val current = _pendingQueued.value?.takeIf { it.first == sessionId }?.second.orEmpty()
    // Only requests actually admitted to the busy queue are candidates for a native steer.
    if (transcript.sessionId == sessionId) transcript.inboxTracker.observe(id, "queue")
    val entry = ai.antigem.domain.model.QueuedMessage(
        id = id,
        text = text,
        attachmentCount = attachmentCount,
        canSendNow = false,
        canDelete = false,
        isPending = true,
        interruptsCurrentTurn = false,
        delivery = ai.antigem.domain.model.QueuedMessageDelivery.SUBMITTING
    )
    _pendingQueued.value = sessionId to (current.filterNot { it.id == id } + entry)
    publishQueuedMessages()
}

internal fun OpenCodeChatBackend.removePendingQueued(sessionId: String, id: String) {
    val current = _pendingQueued.value ?: return
    if (current.first != sessionId) return
    val remaining = current.second.filterNot { it.id == id }
    _pendingQueued.value = if (remaining.isEmpty()) null else sessionId to remaining
    publishQueuedMessages()
}

internal fun OpenCodeChatBackend.clearNativeInbox() {
    _nativeInbox.value = NativeInboxState()
    _pendingQueued.value = null
    _queuedMessages.value = emptyList()
}

internal suspend fun OpenCodeChatBackend.refreshNativeInbox(id: String, capturedScope: OpenCodeBridgeClient.McpLocation? = null) {
    val scope = capturedScope ?: client.mcpLocation(null, id)
    val sequence = ++inboxReadSequence
    val result = client.get("/session/$id/inbox", scope)
    if (sequence != inboxReadSequence || !isCurrentNativeSession(id)) return
    val data = result.getOrNull().obj().a("data")
    if (data == null) {
        // A read error is not proof that queued work has been delivered.
        if (_nativeInbox.value.sessionId == id) {
            _nativeInbox.value = _nativeInbox.value.copy(unavailable = true)
            publishQueuedMessages()
        }
        return
    }
    val items = data.mapNotNull { element ->
        val item = element.obj() ?: return@mapNotNull null
        val itemId = item.str("id") ?: return@mapNotNull null
        if (item.str("sessionID")?.let { it != id } == true) return@mapNotNull null
        val type = item.str("type") ?: return@mapNotNull null
        val payload = item.o("payload")
        val body = payload.str("text").orEmpty()
        // The server owns synthetic instructions; only omit their raw reminder
        // text from the user-facing queue. Never cancel or mutate native inbox items.
        if (type == "synthetic" && (body.trimStart().startsWith("<system-reminder>") ||
                body.trimStart().startsWith("<system-update>"))) return@mapNotNull null
        NativeInboxItem(itemId, type, item.str("delivery").orEmpty(),
            if (type == "synthetic") payload.str("description")?.takeIf { it.isNotBlank() } ?: "系统上下文更新"
            else payload.str("text") ?: payload.str("description").orEmpty())
    }
    if (transcript.sessionId == id) {
        items.filter { it.type == "user" }.forEach { transcript.inboxTracker.observe(it.id, it.delivery) }
    }
    inboxScope = scope
    _nativeInbox.value = NativeInboxState(id, items, busyId = _nativeInbox.value.busyId.takeIf {
        _nativeInbox.value.sessionId == id
    })
    publishQueuedMessages()
}

internal fun OpenCodeChatBackend.scheduleInboxRefresh(id: String, scope: OpenCodeBridgeClient.McpLocation? = null) {
    inboxRefreshJob?.cancel()
    inboxRefreshJob = backendScope.launch(worker) {
        delay(180)
        if (attachedId == id) refreshNativeInbox(id, scope)
    }
}

internal fun OpenCodeChatBackend.changeNativeInboxImpl(sessionId: String, itemId: String, delivery: String?) {
    backendScope.launch(worker) {
        val snapshot = _nativeInbox.value
        val scope = inboxScope ?: return@launch
        if (attachedId != sessionId || snapshot.sessionId != sessionId || snapshot.unavailable ||
            snapshot.busyId != null || snapshot.items.none { it.id == itemId && it.type == "user" }) return@launch
        require(delivery == null || delivery in setOf("queue", "steer"))
        val itemSegment = java.net.URLEncoder.encode(itemId, "UTF-8").replace("+", "%20")
        val route = "/session/$sessionId/inbox/$itemSegment"
        _nativeInbox.value = snapshot.copy(busyId = itemId)
        publishQueuedMessages()
        try {
            val result = if (delivery == null) client.api("DELETE", route, location = scope)
                else client.api("PATCH", route, buildJsonObject { put("delivery", delivery) }, scope)
            result.onFailure { _toasts.tryEmit("无法修改待处理消息：${it.message}") }
            if (result.isSuccess && attachedId == sessionId && transcript.sessionId == sessionId) {
                if (delivery == null) {
                    if (transcript.inboxTracker.cancel(itemId) && transcript.messages[itemId]?.role == "user")
                        transcript.messages.remove(itemId)
                } else transcript.inboxTracker.observe(itemId, delivery, explicitChange = true)
                messagePublisher.schedule()
            }
            if (attachedId == sessionId) refreshNativeInbox(sessionId, scope)
        } finally {
            if (_nativeInbox.value.sessionId == sessionId) {
                _nativeInbox.value = _nativeInbox.value.copy(busyId = null)
                publishQueuedMessages()
            }
        }
    }
}

internal fun OpenCodeChatBackend.sendQueuedNowImpl(id: String) {
    val sessionId = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
    changeNativeInbox(sessionId, id, "steer")
}

internal fun OpenCodeChatBackend.deleteQueuedImpl(id: String) {
    val sessionId = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
    changeNativeInbox(sessionId, id, null)
}

internal fun OpenCodeChatBackend.isCurrentNativeSession(id: String): Boolean =
    attachedId == id && store.currentConversation.value?.let { it.id == id && it.agent == AgentKind.OPENCODE } == true

internal suspend fun OpenCodeChatBackend.nativeSessionStateImpl(sessionId: String): OpenCodeState? {
    val runtimeId = client.sessionRuntimeId(sessionId) ?: return null
    if (ai.antigem.data.local.RustOpenCodeRuntime.isStarting(runtimeId)) return OpenCodeState.CHECKING
    return client.nativeSessionRunning(sessionId)?.let { running ->
        if (running) OpenCodeState.READY else OpenCodeState.OFFLINE
    }
}

/** Verify actual server state before resuming a session in its native TUI. */
internal suspend fun OpenCodeChatBackend.verifyNativeTuiHandoffImpl(id: String): Result<Unit> = withContext(worker) {
    runCatching {
        check(isCurrentNativeSession(id) && id in created) {
            "OpenCode 会话尚未建立或已切换。"
        }
        val location = client.mcpLocation(null, id)
        val active = client.get("/session/active", location).getOrThrow().obj().o("data")
            ?: error("无法确认 OpenCode 原生运行状态。")
        val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
            ?: error("无法确认 OpenCode 待处理任务。")
        val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
            ?: error("无法确认 OpenCode 会话。")
        client.verifyLocation(location)
        check(isCurrentNativeSession(id) && session.str("id") == id &&
            !transcript.isTurnActive && !active.containsKey(id) && inbox.isEmpty() &&
            (session["revert"] == null || session["revert"] == JsonNull)) {
            "OpenCode 会话仍在执行或存在待处理任务、暂存回退，不能确认交接。"
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

/** Native active context, not the full history or the provider's final prompt. */
internal suspend fun OpenCodeChatBackend.readNativeContextImpl(id: String): Result<NativeContextSnapshot> = withContext(worker) {
    runCatching {
        check(isCurrentNativeSession(id) && id in created) { "当前会话尚未建立或已切换。" }
        val location = client.mcpLocation(null, id)
        val data = client.get("/session/$id/context", location).getOrThrow().obj().a("data")
            ?: error("OpenCode 未返回原生上下文列表。")
        client.verifyLocation(location)
        check(isCurrentNativeSession(id)) { "会话已切换。" }
        val entries = data.map { item ->
            val record = item.obj() ?: error("原生上下文记录无效。")
            val type = record.str("type") ?: error("原生上下文记录缺少类型。")
            NativeContextEntry(type, (record.str("text") ?: record.str("summary")
                ?: record.str("description") ?: "").take(240))
        }
        NativeContextSnapshot(id, entries.size, entries.takeLast(20),
            location.isNativeConnected, location)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

internal fun OpenCodeChatBackend.refreshPostCompactionContext(id: String, scope: OpenCodeBridgeClient.McpLocation) {
    val epoch = transcript.postCompactionContext ?: return
    backendScope.launch(worker) {
        if (!isCurrentNativeSession(id) || !ownsFocusedSession(scope) || transcript.postCompactionContext !== epoch) return@launch
        val data = client.get("/experimental/session/$id/context/usage", scope).getOrNull().obj().o("data") ?: return@launch
        if (data.str("sessionID") != id || data.long("compactionCount")?.let { it > 0L } != true) return@launch
        val current = runCatching { client.mcpLocation(null, id, existingObservedOnly = true) }.getOrNull()
        if (!client.sameServer(current, scope) || !isCurrentNativeSession(id) ||
            !ownsFocusedSession(scope) || transcript.postCompactionContext !== epoch) return@launch
        // The provider has not measured the new epoch yet after standalone /compact.
        val measured = data.o("window").long("measured")?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        val estimated = data.long("estimatedTotal")?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        val usage = measured?.let { MetricValue.exact(it) } ?: estimated?.let { MetricValue.estimated(it) } ?: return@launch
        transcript.postCompactionContext = epoch.copy(usage = usage)
        emitNow()
    }
}

/** Let OpenCode queue and execute its own summary; do not synthesize a prompt. */
internal fun OpenCodeChatBackend.requestNativeCompactionImpl(snapshot: NativeContextSnapshot) {
    backendScope.launch(worker) {
        val id = snapshot.sessionId
        if (!snapshot.canCompact || !isCurrentNativeSession(id) || _nativeCompactionRequest.value != null) return@launch
        _nativeCompactionRequest.value = id
        try {
            val location = snapshot.location
            client.verifyLocation(location)
            val active = client.get("/session/active", location).getOrThrow().obj().o("data")
                ?: error("无法确认原生任务状态。")
            val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
                ?: error("无法确认原生待处理任务。")
            val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
                ?: error("无法确认原生会话状态。")
            check(session.str("id") == id && (session["revert"] == null || session["revert"] == JsonNull) &&
                isCurrentNativeSession(id) && !transcript.isTurnActive && !active.containsKey(id) &&
                inbox.isEmpty()) { "会话忙碌或有待处理回退/任务，请稍后再试。" }
            val requestId = newId("msg", descending = false)
            val response = client.post("/session/$id/compact", buildJsonObject {
                put("id", requestId)
                put("delivery", "steer")
            }, location).getOrThrow().obj().o("data")
            check(response.str("id") == requestId && response.str("type") == "compaction") {
                "压缩请求结果未确认，请检查原生待处理任务。"
            }
            _toasts.tryEmit("OpenCode 已接收压缩任务，等待原生执行。")
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            _toasts.tryEmit("压缩请求未确认：${failure.message}。请检查待处理任务，不会自动重试。")
        } finally {
            try {
                if (isCurrentNativeSession(id)) refreshNativeInbox(id, snapshot.location)
            } finally {
                _nativeCompactionRequest.value = null
            }
        }
    }
}

// Only a successful session read is authoritative about the staged boundary.
internal fun OpenCodeChatBackend.publishNativeRevert(id: String, scope: OpenCodeBridgeClient.McpLocation, session: JsonObject?) {
    if (attachedId != id) return
    if (session == null || session.str("id") != id) {
        _nativeRevert.value?.takeIf { it.sessionId == id }?.let { _nativeRevert.value = it.copy(unavailable = true) }
        return
    }
    val revert = session.o("revert")
    val messageId = revert.str("messageID")
    if (session["revert"] != null && session["revert"] != JsonNull && messageId.isNullOrBlank()) {
        _nativeRevert.value?.takeIf { it.sessionId == id }?.let { _nativeRevert.value = it.copy(unavailable = true) }
        return
    }
    val previous = _nativeRevert.value
    val sameBoundary = previous?.sessionId == id && revertRecord == revert && client.sameServer(revertScope, scope)
    val reviewId = if (sameBoundary) previous!!.reviewId else java.util.UUID.randomUUID().toString()
    revertScope = scope
    revertRecord = revert
    _nativeRevert.value = if (messageId == null) null else NativeRevertState(
        id, messageId, revert.a("files").orEmpty().mapNotNull { item ->
            val file = item.obj() ?: return@mapNotNull null
            val path = file.str("file") ?: file.str("path") ?: return@mapNotNull null
            NativeRevertFile(path, file.long("additions"), file.long("deletions"), file.str("patch").orEmpty())
        }, reviewId = reviewId, busy = sameBoundary && previous?.busy == true
    )
}

internal suspend fun OpenCodeChatBackend.refreshNativeRevert(id: String, scope: OpenCodeBridgeClient.McpLocation) {
    val info = client.get("/session/$id", scope).getOrNull().obj().o("data")
    publishNativeRevert(id, scope, info)
}

/** Settle only the boundary the user reviewed. Never clear another client's
 * staged revert in response to a transport error or a failed stage. */
internal fun OpenCodeChatBackend.settleNativeRevertImpl(sessionId: String, messageId: String, reviewId: String, commit: Boolean) {
    backendScope.launch(worker) {
        revertLock.withLock {
            val state = _nativeRevert.value ?: return@withLock
            val scope = revertScope ?: return@withLock
            val expected = revertRecord ?: return@withLock
            if (attachedId != sessionId || state.sessionId != sessionId || state.messageId != messageId ||
                state.reviewId != reviewId || state.unavailable || state.busy || transcript.isTurnActive) {
                _toasts.tryEmit("回退状态已变化或会话忙碌，请重新查看。")
                return@withLock
            }
            _nativeRevert.value = state.copy(busy = true)
            try {
                val current = client.get("/session/$sessionId", scope).getOrThrow().obj().o("data")
                if (attachedId != sessionId || current.str("id") != sessionId ||
                    _nativeRevert.value?.reviewId != reviewId || transcript.isTurnActive || current.o("revert") != expected) {
                    publishNativeRevert(sessionId, scope, current)
                    _toasts.tryEmit("回退状态已变化，请重新查看。")
                    return@withLock
                }
                val result = if (commit) client.post("/session/$sessionId/revert/commit", location = scope)
                    else client.api("DELETE", "/session/$sessionId/revert", location = scope)
                result.onFailure { _toasts.tryEmit("回退操作未确认：${it.message}") }
                refreshNativeRevert(sessionId, scope)
                if (attachedId == sessionId) reload(sessionId)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                _toasts.tryEmit("无法确认回退状态：${failure.message}")
                refreshNativeRevert(sessionId, scope)
            } finally {
                _nativeRevert.value?.takeIf { it.sessionId == sessionId && it.reviewId == reviewId }
                    ?.let { _nativeRevert.value = it.copy(busy = false) }
            }
        }
    }
}

internal suspend fun OpenCodeChatBackend.mcpSettingsLocationImpl(conversation: Conversation?, globalDirectory: String? = null): OpenCodeBridgeClient.McpLocation = withContext(worker) {
    val direct = conversation?.takeIf { it.agent == AgentKind.OPENCODE && !it.paseo && it.acpProvider == null }
    val sessionId = direct?.id?.takeIf { client.sessionRuntimeId(it) != null || it in created }
    client.mcpLocation(if (direct != null) mcpDirectory(direct) else globalDirectory, sessionId)
}

/** Export only from the generation that supplied the listed session identity. */
internal suspend fun OpenCodeChatBackend.exportNativeSessionImpl(id: String, sanitize: Boolean): Result<String> = withContext(worker) {
    runCatching {
        val scope = client.mcpLocation(null, id)
        check(client.sameServer(sessionListScopes[scope.runtimeId], scope) && conversationCatalog.nativeRows.any { it.id == id }) {
            "会话列表已失效或该会话尚未建立，请刷新后重试。"
        }
        client.exportNativeSession(id, sanitize, scope).getOrThrow()
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

internal fun OpenCodeChatBackend.nativeTransferDirectory(): String? = ai.antigem.data.agent.activeWorkspaceUri().removePrefix("file://")
    .takeIf { it.startsWith("/") }
    ?.let { ai.antigem.data.local.RuntimeEnvironments.projectPathForCurrent(application, it) }

internal suspend fun OpenCodeChatBackend.prepareNativeImportImpl(text: String): Result<NativeImportReview> = withContext(worker) {
    runCatching {
        val location = client.mcpLocation(null)
        check(location.isNativeConnected) { "OpenCode native service is not running" }
        val directory = nativeTransferDirectory() ?: error("请先通过现有工作区入口选择目标项目。")
        require(text.toByteArray(Charsets.UTF_8).size <= 16 * 1024 * 1024) { "归档超过 16 MiB 上限。" }
        val root = OpenCodeJson.parseToJsonElement(text).obj() ?: error("不是 OpenCode JSON 归档。")
        val data = if (root.containsKey("data")) root.o("data") ?: error("归档 data 无效。") else root
        val info = data.o("info") ?: error("归档缺少会话信息。")
        val messages = data.a("messages") ?: error("归档缺少原生消息。")
        val id = info.str("id")?.takeIf { it.isNotBlank() } ?: error("归档缺少会话 ID。")
        require(messages.all { it is JsonObject }) { "归档包含无效消息记录。" }
        client.verifyLocation(location)
        check(nativeTransferDirectory() == directory) { "目标工作区已切换，请重新选择文件。" }
        NativeImportReview(id, info.str("title").orEmpty(), messages.size, info.str("parentID"),
            directory, info["permissions"] != null && info["permissions"] != JsonNull, info, messages, location)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

internal suspend fun OpenCodeChatBackend.confirmNativeImportImpl(review: NativeImportReview): Result<String> = withContext(worker) {
    runCatching {
        client.verifyLocation(review.location)
        check(nativeTransferDirectory() == review.directory) { "目标工作区已切换，请重新审阅。" }
        check(review.submitted.compareAndSet(false, true)) { "该审阅已经提交，请先刷新原生历史。" }
        val id = client.importNativeSession(review.info, review.messages, review.directory, review.location).getOrThrow()
        scheduleRefresh()
        id
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

internal suspend fun OpenCodeChatBackend.readMoveSource(id: String, location: OpenCodeBridgeClient.McpLocation): JsonObject {
    check(client.sameServer(sessionListScopes[location.runtimeId], location) && conversationCatalog.nativeRows.any { it.id == id }) {
        "原生会话列表已失效，请刷新。"
    }
    check(store.currentConversation.value?.id != id) { "请先离开要移动的聊天，再操作历史记录。" }
    val active = client.get("/session/active", location).getOrThrow().obj().o("data")
        ?: error("无法确认原生运行状态。")
    val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
        ?: error("无法确认原生待处理任务。")
    val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
        ?: error("无法确认原生会话位置。")
    check(session.str("id") == id && session.str("parentID").isNullOrBlank()) { "仅支持从根会话发起移动。" }
    check(!active.containsKey(id) && inbox.isEmpty() &&
        (session["revert"] == null || session["revert"] == JsonNull) &&
        store.currentConversation.value?.id != id) { "会话有正在执行或待处理的任务、暂存回退，或已打开，请先处理。" }
    return session
}

internal suspend fun OpenCodeChatBackend.prepareNativeMoveImpl(id: String): Result<NativeMoveReview> = withContext(worker) {
    runCatching {
        val location = client.mcpLocation(null, id)
        val destination = nativeTransferDirectory() ?: error("请先通过工作区入口选择目标项目。")
        val session = readMoveSource(id, location)
        val source = session.o("location").str("directory") ?: error("会话缺少源目录。")
        check(source != destination) { "会话已在该工作区。" }
        check(nativeTransferDirectory() == destination) { "目标项目已切换，请重新审阅。" }
        client.verifyLocation(location)
        NativeMoveReview(id, session.str("title").orEmpty(), source, destination, location)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

/** true means the root location was confirmed; false means accepted but not yet observed. */
internal suspend fun OpenCodeChatBackend.confirmNativeMoveImpl(review: NativeMoveReview): Result<Boolean> = withContext(worker) {
    runCatching {
        client.verifyLocation(review.location)
        val before = readMoveSource(review.id, review.location)
        check(before.o("location").str("directory") == review.source &&
            nativeTransferDirectory() == review.destination) { "源会话或目标工作区已变化，请重新审阅。" }
        check(review.submitted.compareAndSet(false, true)) { "移动请求已经提交，请先检查历史和待处理任务。" }
        try {
            client.moveNativeSession(review.id, review.destination, review.location).getOrThrow()
            val after = client.get("/session/${review.id}", review.location).getOrNull().obj().o("data")
            val confirmed = after.str("id") == review.id &&
                after.o("location").str("directory") == review.destination
            if (confirmed && after != null) updateNativeLocation(after)
            confirmed
        } finally { scheduleRefresh() }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

/** A native location change also updates the active chat's app-side workspace metadata. */
internal fun OpenCodeChatBackend.updateNativeLocation(session: JsonObject) {
    val id = session.str("id") ?: return
    val directory = session.o("location").str("directory")?.takeIf { it.startsWith("/") } ?: return
    val uri = "file://$directory"
    conversationCatalog.nativeRows = conversationCatalog.nativeRows.map {
        if (it.id == id) it.copy(workspaceUri = uri, workingDirectory = directory) else it
    }
    store.currentConversation.value?.takeIf { it.id == id && it.agent == AgentKind.OPENCODE }?.let {
        store.currentConversation.value = it.copy(workspaceUri = uri, workingDirectory = directory)
    }
    conversationCatalog.publish()
}

internal suspend fun OpenCodeChatBackend.readNativePluginsImpl(previous: NativePluginInventory? = null, checkUpdates: Boolean = false):
    Result<NativePluginInventory> = withContext(worker) {
    runCatching {
        val directory = nativeTransferDirectory() ?: error("请先选择工作区。")
        val location = previous?.location ?: client.mcpLocation(directory)
        check(location.directory == directory) { "工作区已切换，请刷新插件目录。" }
        val items = client.listNativePlugins(location, checkUpdates).getOrThrow()
        check(nativeTransferDirectory() == directory) { "工作区已切换，请刷新插件目录。" }
        NativePluginInventory(directory, items, location.isNativeConnected,
            location.isNativeConnected, location)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

internal suspend fun OpenCodeChatBackend.updateNativePluginImpl(snapshot: NativePluginInventory, reviewed: OpenCodeBridgeClient.NativePlugin):
    Result<Unit> = runCatching {
        ComponentTasks.awaitOwned("opencode:plugin-write:${snapshot.directory}", application.getString(R.string.shared_tools_working)) {
            withContext(worker) {
                val target = reviewed.target ?: error("只能更新官方包插件。")
                check(reviewed.sourceType == "package" && reviewed.outdated && !reviewed.updating &&
                    reviewed in snapshot.entries && snapshot.canUpdate)
                check(nativeTransferDirectory() == snapshot.directory) { "工作区已切换，请刷新。" }
                val fresh = client.listNativePlugins(snapshot.location).getOrThrow()
                check(fresh.any { it == reviewed }) { "插件状态已变化，请重新检查更新。" }
                val active = client.get("/session/active", snapshot.location).getOrThrow().obj().o("data")
                    ?: error("无法确认运行中的会话。")
                check(active.isEmpty() && nativeTransferDirectory() == snapshot.directory) {
                    "存在运行中的原生会话或工作区已变化，请稍后更新。"
                }
                client.updateNativePlugin(target, snapshot.location).getOrThrow()
            }
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun OpenCodeChatBackend.installNativePluginImpl(snapshot: NativePluginInventory, packageSpec: String): Result<Unit> =
    runCatching {
        val runtime = RuntimeEnvironments.current(application)
        ComponentTasks.awaitOwned("opencode:plugin-write:${snapshot.directory}", application.getString(R.string.shared_tools_working)) {
            withContext(worker) {
                val spec = packageSpec.trim()
                require(spec.length in 1..214 &&
                    spec.matches(Regex("^(@[a-z0-9-~][a-z0-9-._~]*/)?[a-z0-9-~][a-z0-9-._~]*(@[A-Za-z0-9._^~-]+)?$"))) {
                    "请输入有效的 npm 插件包名（例如 @tavily/opencode-plugin 或 opencode-mem）。"
                }
                check(!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                    "远程模式暂不支持直接安装 npm 插件，请在远程终端运行 opencode plugin add $spec。"
                }
                check(RuntimeEnvironments.current(application).identity == runtime.identity) { "运行环境已变化，请刷新后重试。" }
                check(runtime.isInstalled && runtime.supportsStdio) { "本地 OpenCode 运行环境不可用。" }
                check(nativeTransferDirectory() == snapshot.directory) { "工作区已切换，请刷新后重试。" }
                val binary = ai.antigem.data.local.RuntimeEnvironments.resolveManagedCli(runtime, "opencode")
                    ?: runtime.resolveExecutable("opencode", runtime.homePath, emptyMap())
                val result = runtime.executeArgv(
                    listOf(binary, "plugin", "add", spec),
                    timeoutSeconds = 180,
                    workingDir = snapshot.directory
                )
                check(result.exitCode == 0) {
                    val detail = result.output.trim().lines().lastOrNull { it.isNotBlank() }?.take(160)
                    if (detail.isNullOrBlank()) "安装插件失败（退出码 ${result.exitCode}）。"
                    else "安装插件失败：$detail"
                }
                _nativePluginRevision.value += 1
            }
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
