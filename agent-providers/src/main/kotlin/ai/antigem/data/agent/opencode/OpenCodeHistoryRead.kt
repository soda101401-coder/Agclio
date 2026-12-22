package ai.antigem.data.agent.opencode

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Loads the chat's messages, pending approvals and questions from OpenCode (on [worker]). */
internal suspend fun OpenCodeChatBackend.reload(id: String, capturedScope: OpenCodeBridgeClient.McpLocation? = null, recentOnly: Boolean = false): Boolean {
    if (!isCurrentNativeSession(id)) return false
    val read = OpenCodeTranscript.InteractionRead()
    transcript.interactionRead = read
    return try {
        reload(id, capturedScope, recentOnly, read)
    } finally {
        if (transcript.interactionRead === read) transcript.interactionRead = null
    }
}

private suspend fun OpenCodeChatBackend.reload(
    id: String,
    capturedScope: OpenCodeBridgeClient.McpLocation?,
    recentOnly: Boolean,
    read: OpenCodeTranscript.InteractionRead,
): Boolean {
    val turnAtStart = turnStartedAt
    val executionSeqAtStart = transcript.executionSeq
    val wasActive = transcript.isTurnActive
    // Focus changes before the worker attaches the new transcript. Also keep
    // newer live messages and interactions when history overlaps a native turn.
    fun stillCurrent() = isCurrentNativeSession(id) && turnStartedAt == turnAtStart &&
        transcript.executionSeq == executionSeqAtStart && transcript.isTurnActive == wasActive
    if (!stillCurrent()) return false
    val permissionSequenceAtStart = permissionReadSequence
    val modelRevisionAtStart = nativeControlLane.modelRevision
    val scope = capturedScope ?: try {
        client.mcpLocation(null, id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (stillCurrent()) _conversationError.value = "无法连接此会话的 OpenCode 实例：${error.message}"
        return false
    }
    val history = client.readCursorPages("/session/$id/message?limit=200&order=desc", scope, if (recentOnly) 1 else 10)
        .getOrElse { e ->
            if (stillCurrent()) _conversationError.value = "无法加载此聊天：${e.message}"
            return false
        }
    val items = history.items
    val (activeStatus, sessionInfo, interactions) = coroutineScope {
        val statusRead = async { client.get("/session/active", scope).getOrNull().obj().o("data") }
        val sessionRead = async { client.get("/session/$id", scope).getOrNull().obj().o("data") }
        val permissionRead = async { client.get("/session/$id/permission", scope).getOrNull().obj().a("data")?.mapNotNull { it.obj() } }
        val formRead = async { client.get("/session/$id/form", scope).getOrNull().obj().a("data")?.mapNotNull { it.obj() } }
        Triple(statusRead.await(), sessionRead.await(), permissionRead.await() to formRead.await())
    }
    if (activeStatus == null) {
        if (stillCurrent()) _notice.value = "暂无法确认 CLI 任务状态，等待重新同步。"
        return false
    }
    val active = activeStatus.containsKey(id)
    val (perms, forms) = interactions
    try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return false }
    if (!stillCurrent()) return false
    refreshNativeInbox(id, scope)
    try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return false }
    if (!stillCurrent()) return false
    if (recentOnly) {
        if (active || transcript.isTurnActive) return false
        if (history.complete) transcript.loadHistory(items, false, preserveInteractions = true)
        else if (!transcript.mergeRecentHistory(items, preserveInteractions = true)) return reload(id, scope)
    } else {
        transcript.loadHistory(items, active, preserveInteractions = true)
        if (!history.complete) _conversationError.value = "历史尚未全部读取，当前仅显示最近一部分消息。"
    }
    val permissions = perms?.mapNotNull { permissionOf(it)?.takeIf { item -> item.sessionId == id } }
    val pendingForms = forms?.mapNotNull { f ->
        if (f.str("sessionID")?.let { it != id } == true ||
            f.o("state").str("status")?.let { it != "pending" } == true) return@mapNotNull null
        val fid = f.str("id") ?: return@mapNotNull null
        OpenCodeTranscript.Form(fid, id, f.str("title").orEmpty(), f.a("fields").orEmpty().mapNotNull { it.obj() },
            f.o("metadata") ?: JsonObject(emptyMap()))
    }
    if (transcript.restoreInteractions(read, permissions, pendingForms, active)) {
        permissionScope = if (permissions != null) scope else permissionScope?.takeIf {
            client.sameServer(it, scope) && read.permissions.any { id -> id in transcript.pendingPermissions }
        }
        formScope = if (pendingForms != null) scope else formScope?.takeIf {
            client.sameServer(it, scope) && read.forms.any { id -> id in transcript.pendingForms }
        }
    }
    publishNativeRevert(id, scope, sessionInfo)
    sessionInfo?.let { s ->
        if (s.str("id") == id) updateNativeLocation(s)
        if (nativeControlLane.allowsModelRead(modelRevisionAtStart) && s.str("id") == id)
            publishNativeModelControl(id, scope, s.o("model"))
        if (permissionSequenceAtStart == permissionReadSequence && isCurrentNativeSession(id)) {
            scheduleEffectivePermission(id, scope, s)
        }
    }
    if (active) {
        running.add(id)
        lastActivityAt = System.currentTimeMillis()
        startWatchdog()
    } else running.remove(id)
    val catalogUpdated = updateSessionSummary(id, sessionInfo, activeStatus, scope)
    if (!catalogUpdated) conversationCatalog.publish()
    emitNow()
    // Only active or previously observed requests need recovery; idle children are not queried.
    val candidates = activeStatus.keys.filter { childId ->
        conversationCatalog.nativeRows.any { it.id == childId && it.parentConversationId != null }
    } + _childInteractions.value.filter { it.parentId == id }.map { it.sessionId }
    for (childId in candidates.distinct()) {
        if (!isCurrentNativeSession(id)) break
        childInteractionRefresh.schedule(Triple(id, childId, scope))
    }
    return catalogUpdated
}

internal fun OpenCodeChatBackend.permissionOf(p: JsonObject): OpenCodeTranscript.Permission? {
    val id = p.str("id") ?: return null
    return OpenCodeTranscript.Permission(
        id = id,
        sessionId = p.str("sessionID").orEmpty(),
        action = p.str("action").orEmpty(),
        resources = p.a("resources").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        save = p.a("save").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        toolCallId = p.o("source").str("id"),
        messageId = p.o("source").str("messageID"),
        metadata = p.o("metadata") ?: JsonObject(emptyMap())
    )
}
