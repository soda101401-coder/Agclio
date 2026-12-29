package com.agclio.data.agent.opencode

import com.agclio.core.resources.R
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeContextEntry
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeContextSnapshot
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeImportReview
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeMoveReview
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativePluginInventory
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeRevertFile
import com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeRevertState
import com.agclio.data.local.ComponentTasks
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.openCodeTransfer
import com.agclio.data.session.readFocusedOpenCodeContext
import com.agclio.data.session.requestFocusedOpenCodeCompaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun OpenCodeSessionFacade.readNativeContextImpl(id: String): Result<NativeContextSnapshot> = withContext(Dispatchers.IO) {
    runCatching {
        check(isCurrentNativeSession(id)) { "当前会话尚未建立或已切换。" }
        val location = locationForNativeSession(id)
        val data = readOwnedContext(id, location).obj().a("data")
            ?: error("OpenCode 未返回原生上下文列表。")
        client.verifyLocation(location)
        check(isCurrentNativeSession(id)) { "会话已切换。" }
        val entries = data.map { item ->
            val record = item.obj() ?: error("原生上下文记录无效。")
            val type = record.str("type") ?: error("原生上下文记录缺少类型。")
            NativeContextEntry(
                type = type,
                preview = (record.str("text") ?: record.str("summary") ?: record.str("description") ?: "").take(240),
            )
        }
        NativeContextSnapshot(
            sessionId = id,
            count = entries.size,
            entries = entries.takeLast(20),
            canCompact = location.isNativeConnected,
            location = location,
        )
    }.onFailure { if (it is CancellationException) throw it }
}

/** Let OpenCode queue and execute its own summary; do not synthesize a prompt. */
internal fun OpenCodeSessionFacade.requestNativeCompactionImpl(snapshot: NativeContextSnapshot) {
    scope.launch(Dispatchers.IO) {
        val id = snapshot.sessionId
        if (!snapshot.canCompact || !isCurrentNativeSession(id) || isStreaming.value ||
            !_nativeCompactionRequest.compareAndSet(null, id)) return@launch
        try {
            val location = snapshot.location
            val bridge = RustPublicServices.sharedBridgeScope()
            client.verifyLocation(location)
            rustBackend.requestFocusedOpenCodeCompaction(id, location.runtimeId, location.connection?.generation,
                OpenCodeSessionFacade.newId("msg", descending = false)) {
                isCurrentNativeSession(id) && !isStreaming.value && RustPublicServices.sharedBridgeScope() == bridge
            }.getOrThrow()
            client.verifyLocation(location)
            _toasts.tryEmit("OpenCode 已接收压缩任务，等待原生执行。")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            _toasts.tryEmit("压缩请求未确认：${failure.message}。请检查待处理任务，不会自动重试。")
        } finally {
            _nativeCompactionRequest.value = null
        }
    }
}

private fun OpenCodeSessionFacade.publishNativeRevert(id: String, scope: OpenCodeBridgeClient.McpLocation, session: JsonObject?) {
    if (!isCurrentNativeSession(id)) return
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
        sessionId = id,
        messageId = messageId,
        files = revert.a("files").orEmpty().mapNotNull { item ->
            val file = item.obj() ?: return@mapNotNull null
            val path = file.str("file") ?: file.str("path") ?: return@mapNotNull null
            NativeRevertFile(path, file.long("additions"), file.long("deletions"), file.str("patch").orEmpty())
        },
        reviewId = reviewId,
        busy = sameBoundary && previous?.busy == true,
    )
}

private suspend fun OpenCodeSessionFacade.readOwnedContext(
    id: String, location: OpenCodeBridgeClient.McpLocation, revert: Boolean = false,
): JsonElement {
    client.verifyLocation(location)
    val owner = RustPublicServices.sharedBridgeScope()
    val action = if (revert) "revert_status" else "context"
    // Older external servers retain the same read-only view; local commands
    // and modern peers consume the unified Rust session interface.
    if (!location.isNative && rustBackend.currentCapabilities(id)?.supportsNativeAction(action) != true) {
        val path = if (revert) "/session/$id" else "/session/$id/context"
        val response = client.get(path, location).getOrThrow()
        return if (revert) response.obj().o("data") ?: JsonNull else response
    }
    return rustBackend.readFocusedOpenCodeContext(id, location.runtimeId, location.connection?.generation, revert) {
        isCurrentNativeSession(id) && RustPublicServices.sharedBridgeScope() == owner
    }.getOrThrow()
}

internal suspend fun OpenCodeSessionFacade.refreshNativeRevert(id: String, scope: OpenCodeBridgeClient.McpLocation) {
    val info = runCatching { readOwnedContext(id, scope, revert = true) }
        .onFailure { if (it is CancellationException) throw it }.getOrNull().obj()
    client.verifyLocation(scope)
    publishNativeRevert(id, scope, info)
}

/** Settle only the boundary the user reviewed. */
internal fun OpenCodeSessionFacade.settleNativeRevertImpl(
    sessionId: String,
    messageId: String,
    reviewId: String,
    commit: Boolean,
) {
    scope.launch(Dispatchers.IO) {
        revertLock.withLock {
            val state = _nativeRevert.value ?: return@withLock
            val location = revertScope ?: locationForNativeSession(sessionId)
            val expected = revertRecord
            if (expected == null || !isCurrentNativeSession(sessionId) || state.sessionId != sessionId || state.messageId != messageId ||
                state.reviewId != reviewId || state.unavailable || state.busy || isStreaming.value
            ) {
                _toasts.tryEmit("回退状态已变化或会话忙碌，请重新查看。")
                return@withLock
            }
            _nativeRevert.value = state.copy(busy = true)
            try {
                client.verifyLocation(location)
                fun stillCurrent(): Boolean = isCurrentNativeSession(sessionId) &&
                    _nativeRevert.value?.reviewId == reviewId && !isStreaming.value &&
                    revertRecord == expected && client.sameServer(revertScope, location)
                check(stillCurrent()) { "回退状态已变化，请重新查看。" }
                val result = rustBackend.revertCurrentOpenCode(sessionId, buildJsonObject {
                    put("action", if (commit) "commit" else "cancel")
                    put("expectedRevert", expected)
                }, runtimeId = location.runtimeId, generation = location.connection?.generation,
                    mayDispatch = ::stillCurrent)
                result.onFailure { _toasts.tryEmit("回退操作未确认：${it.message}") }
                refreshNativeRevert(sessionId, location)
                if (isCurrentNativeSession(sessionId)) rustBackend.selectConversation(sessionId)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                _toasts.tryEmit("无法确认回退状态：${failure.message}")
                refreshNativeRevert(sessionId, location)
            } finally {
                _nativeRevert.value?.takeIf { it.sessionId == sessionId && it.reviewId == reviewId }
                    ?.let { _nativeRevert.value = it.copy(busy = false) }
            }
        }
    }
}

internal suspend fun OpenCodeSessionFacade.prepareNativeImportImpl(text: String): Result<NativeImportReview> = withContext(Dispatchers.IO) {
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
        NativeImportReview(
            id = id,
            title = info.str("title").orEmpty(),
            messageCount = messages.size,
            parentId = info.str("parentID"),
            directory = directory,
            carriesPermissions = info["permissions"] != null && info["permissions"] != JsonNull,
            info = info,
            messages = messages,
            location = location,
        )
    }.onFailure { if (it is CancellationException) throw it }
}

internal suspend fun OpenCodeSessionFacade.confirmNativeImportImpl(review: NativeImportReview): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        client.verifyLocation(review.location)
        check(nativeTransferDirectory() == review.directory) { "目标工作区已切换，请重新审阅。" }
        check(review.submitted.compareAndSet(false, true)) { "该审阅已经提交，请先刷新原生历史。" }
        val id = client.importNativeSession(review.info, review.messages, review.directory, review.location).getOrThrow()
        rustBackend.refreshSessions()
        id
    }.onFailure { if (it is CancellationException) throw it }
}

private fun OpenCodeSessionFacade.usesRustTransfer(location: OpenCodeBridgeClient.McpLocation): Boolean =
    location.isNative || RustPublicServices.hasSharedBridgeCapability("opencode-native-transfer-v1")

private suspend fun OpenCodeSessionFacade.nativeTransfer(
    id: String, location: OpenCodeBridgeClient.McpLocation, action: String, params: JsonObject,
    stillCurrent: () -> Boolean,
): JsonElement {
    val bridge = RustPublicServices.sharedBridgeScope()
    client.verifyLocation(location)
    val response = rustBackend.openCodeTransfer(id, action, params, location.runtimeId, location.connection?.generation) {
        RustPublicServices.sharedBridgeScope() == bridge && stillCurrent()
    }.getOrThrow()
    client.verifyLocation(location)
    check(RustPublicServices.sharedBridgeScope() == bridge && stillCurrent()) { "OpenCode 会话归属已变化。" }
    return response
}

private suspend fun OpenCodeSessionFacade.readMoveSource(id: String, location: OpenCodeBridgeClient.McpLocation): JsonObject {
    check(conversations.value.any { it.id == id }) { "原生会话列表已失效，请刷新。" }
    check(currentConversation.value?.id != id) { "请先离开要移动的聊天，再操作历史记录。" }
    val active = client.get("/session/active", location).getOrThrow().obj().o("data")
        ?: error("无法确认原生运行状态。")
    val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
        ?: error("无法确认原生待处理任务。")
    val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
        ?: error("无法确认原生会话位置。")
    check(session.str("id") == id && session.str("parentID").isNullOrBlank()) { "仅支持从根会话发起移动。" }
    check(
        !active.containsKey(id) &&
            inbox.isEmpty() &&
            (session["revert"] == null || session["revert"] == JsonNull) &&
            currentConversation.value?.id != id,
    ) { "会话有正在执行或待处理的任务、暂存回退，或已打开，请先处理。" }
    return session
}

internal suspend fun OpenCodeSessionFacade.prepareNativeMoveImpl(id: String): Result<NativeMoveReview> = withContext(Dispatchers.IO) {
    runCatching {
        val location = locationForNativeSession(id)
        val destination = nativeTransferDirectory() ?: error("请先通过工作区入口选择目标项目。")
        val bridgeScope = RustPublicServices.sharedBridgeScope()
        val native = usesRustTransfer(location)
        fun current() = RustPublicServices.sharedBridgeScope() == bridgeScope &&
            conversations.value.any { it.id == id } && currentConversation.value?.id != id && nativeTransferDirectory() == destination
        check(current()) { "源会话或目标工作区已变化，请重新审阅。" }
        val session = if (native) nativeTransfer(id, location, "move_review",
            buildJsonObject { put("directory", destination) }, ::current).obj()
        else readMoveSource(id, location)
        if (native) check(session.o("key").str("conversationId") == id && session.str("destination") == destination) {
            "OpenCode 未返回对应会话的移动审阅。"
        }
        val source = (if (native) session.str("source") else session.o("location").str("directory"))
            ?: error("会话缺少源目录。")
        check(source != destination) { "会话已在该工作区。" }
        check(current()) { "目标项目已切换，请重新审阅。" }
        client.verifyLocation(location)
        NativeMoveReview(id, session.str("title").orEmpty(), source, destination, location, bridgeScope)
    }.onFailure { if (it is CancellationException) throw it }
}

/** true means the root location was confirmed; false means accepted but not yet observed. */
internal suspend fun OpenCodeSessionFacade.confirmNativeMoveImpl(review: NativeMoveReview): Result<Boolean> = withContext(Dispatchers.IO) {
    runCatching {
        client.verifyLocation(review.location)
        fun current() = RustPublicServices.sharedBridgeScope() == review.bridgeScope &&
            conversations.value.any { it.id == review.id } && currentConversation.value?.id != review.id &&
            nativeTransferDirectory() == review.destination
        check(current()) { "源会话或目标工作区已变化，请重新审阅。" }
        val native = usesRustTransfer(review.location)
        if (!native) {
            val before = readMoveSource(review.id, review.location)
            check(before.o("location").str("directory") == review.source && current()) {
                "源会话或目标工作区已变化，请重新审阅。"
            }
        }
        check(review.submitted.compareAndSet(false, true)) { "移动请求已经提交，请先检查历史和待处理任务。" }
        try {
            if (native) {
                val receipt = nativeTransfer(review.id, review.location, "move_session", buildJsonObject {
                    put("directory", review.destination); put("expectedSource", review.source); put("delivery", "queue")
                }, ::current).obj()
                check(receipt.o("key").str("conversationId") == review.id &&
                    receipt.str("destination") == review.destination && receipt.str("accepted") == "true") {
                    "OpenCode 未确认接受移动。"
                }
                receipt.str("observed") == "true"
            } else {
                client.moveNativeSession(review.id, review.destination, review.location).getOrThrow()
                val after = client.get("/session/${review.id}", review.location).getOrNull().obj().o("data")
                after.str("id") == review.id && after.o("location").str("directory") == review.destination
            }
        } finally {
            rustBackend.refreshSessions()
        }
    }.onFailure { if (it is CancellationException) throw it }
}

internal suspend fun OpenCodeSessionFacade.readNativePluginsImpl(
    previous: NativePluginInventory? = null,
    checkUpdates: Boolean = false,
    observedLocation: OpenCodeBridgeClient.McpLocation? = null,
): Result<NativePluginInventory> = withContext(Dispatchers.IO) {
    runCatching {
        val directory = nativeTransferDirectory() ?: error("请先选择工作区。")
        val location = observedLocation ?: previous?.location ?: client.mcpLocation(directory)
        check(location.directory == directory) { "工作区已切换，请刷新插件目录。" }
        // An event's pinned location may never fall back to a new binding or native mutation.
        if (observedLocation != null) { check(!checkUpdates); client.verifyLocation(location) }
        val items = client.listNativePlugins(location, checkUpdates).getOrThrow()
        if (observedLocation != null) client.verifyLocation(location)
        check(nativeTransferDirectory() == directory) { "工作区已切换，请刷新插件目录。" }
        NativePluginInventory(directory, items, location.isNativeConnected, location.isNativeConnected, location)
    }.onFailure { if (it is CancellationException) throw it }
}

internal suspend fun OpenCodeSessionFacade.updateNativePluginImpl(
    snapshot: NativePluginInventory,
    reviewed: OpenCodeBridgeClient.NativePlugin,
): Result<Unit> = runCatching {
    ComponentTasks.awaitOwned("opencode:plugin-write:${snapshot.directory}", application.getString(R.string.shared_tools_working)) {
        withContext(Dispatchers.IO) {
            val target = reviewed.target ?: error("只能更新官方包插件。")
            check(
                reviewed.sourceType == "package" &&
                    reviewed.outdated &&
                    !reviewed.updating &&
                    reviewed in snapshot.entries &&
                    snapshot.canUpdate,
            )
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
}.onFailure { if (it is CancellationException) throw it }

internal suspend fun OpenCodeSessionFacade.installNativePluginImpl(
    snapshot: NativePluginInventory,
    packageSpec: String,
): Result<Unit> = runCatching {
    val runtime = RuntimeEnvironments.current(application)
    ComponentTasks.awaitOwned("opencode:plugin-write:${snapshot.directory}", application.getString(R.string.shared_tools_working)) {
        withContext(Dispatchers.IO) {
            check(!AuthPreferences.currentRemoteMode) {
                "远程模式暂不支持直接安装 npm 插件，请在远程终端运行 opencode plugin add ${packageSpec.trim()}。"
            }
            val profile=com.agclio.data.local.AgentPersistentStorage.activeProfile(application)
            check(RuntimeEnvironments.current(application).identity==runtime.identity &&
                snapshot.location.runtimeId==runtime.id && nativeTransferDirectory()==snapshot.directory)
            val entries=client.installNativePlugin(packageSpec.trim(),snapshot.location,profile).getOrThrow()
            check(com.agclio.data.local.AgentPersistentStorage.activeProfile(application)==profile &&
                RuntimeEnvironments.current(application).identity==runtime.identity && nativeTransferDirectory()==snapshot.directory)
            // This is the verified native inventory receipt, not a synthetic revision count.
            _nativePluginChanges.emit(NativePluginInventory(snapshot.directory,entries,
                snapshot.location.isNativeConnected,snapshot.location.isNativeConnected,snapshot.location))

        }
    }
}.onFailure { if (it is CancellationException) throw it }

/** Export only from a verified OpenCode native service generation. */
internal suspend fun OpenCodeSessionFacade.exportNativeSessionImpl(id: String, sanitize: Boolean): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        val scope = locationForNativeSession(id)
        check(conversations.value.any { it.id == id }) {
            "会话列表已失效或该会话尚未建立，请刷新后重试。"
        }
        if (usesRustTransfer(scope)) {
            // The native archive is generated by OpenCode, never by display-message reconstruction.
            // Physical file creation and the user's save/share destination remain with Android.
            nativeTransfer(id, scope, "export", buildJsonObject { put("sanitize", sanitize) }) {
                conversations.value.any { it.id == id }
            }.toString()
        } else client.exportNativeSession(id, sanitize, scope).getOrThrow()
    }.onFailure { if (it is CancellationException) throw it }
}


internal suspend fun OpenCodeSessionFacade.readNativeDirectory(location: OpenCodeBridgeClient.McpLocation, action: String, legacyPath: String): Result<JsonElement> = runCatching {
    client.verifyLocation(location)
    val owner = RustPublicServices.sharedBridgeScope()
    if (!location.isNative && !RustPublicServices.hasSharedBridgeCapability("opencode-native-directory-actions-v1")) {
        return@runCatching client.get(legacyPath, location).getOrThrow()
    }
    val headers = if (location.isNative) {
        val connection = checkNotNull(location.connection) { "OpenCode 服务未运行。" }
        mapOf("x-agclio-opencode-generation" to connection.generation)
    } else emptyMap()
    val response = rustBackend.providerAction(action, buildJsonObject {
        location.directory?.let { put("directory", it) }
    }, runtimeId = location.runtimeId, headers = headers,
        mayDispatch = { RustPublicServices.sharedBridgeScope() == owner }).getOrThrow()
    client.verifyLocation(location)
    check(RustPublicServices.sharedBridgeScope() == owner) { "OpenCode 目录所属环境已切换。" }
    response
}.onFailure { if (it is CancellationException) throw it }

