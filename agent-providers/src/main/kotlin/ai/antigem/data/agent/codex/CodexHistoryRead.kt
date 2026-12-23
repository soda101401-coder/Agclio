package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexChatBackend.Companion.TAG
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.ChatMessage
import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class CodexHistorySnapshot(
    val response: JsonObject,
    val thread: JsonObject,
    val turns: List<JsonObject>,
)

/** Identity, not only the thread ID: reopening A must not accept work from the earlier A. */
internal class CodexHistoryFocus(val id: String?)

internal class CodexHistoryRead(
    val focus: CodexHistoryFocus,
    val transcript: CodexTranscript,
    val full: Boolean,
) {
    val lifecycle = transcript.historyLifecycleRevision
    var inFlight = true
}

internal enum class CodexHistoryReload(val transcriptApplied: Boolean, val catalogUpdated: Boolean) {
    NOT_APPLIED(false, false),
    LIVE_ADVANCED(false, false),
    TRANSCRIPT_ONLY(true, false),
    TRANSCRIPT_AND_CATALOG(true, true);

    fun shouldPublish(keepVisibleHistory: Boolean): Boolean = transcriptApplied || this == LIVE_ADVANCED || !keepVisibleHistory
}

/** Hold paged reads off the live transcript until every requested page succeeds. */
internal suspend fun readCodexHistorySnapshot(
    id: String,
    completedTurnOnly: Boolean,
    request: suspend (String, JsonObject) -> Result<JsonElement>,
): Result<CodexHistorySnapshot> {
    val response = request("thread/read", buildJsonObject { put("threadId", id) })
        .getOrElse { return Result.failure(it) }.obj()
        ?: return Result.failure(IllegalStateException("Codex 没有返回有效的会话记录。"))
    val thread = response.o("thread")?.takeIf { it.str("id") == id }
        ?: return Result.failure(IllegalStateException("Codex 返回的会话与请求不一致。"))
    val turns = mutableListOf<JsonObject>()
    var cursor: String? = null
    var pages = 0
    do {
        val page = request("thread/turns/list", buildJsonObject {
            put("threadId", id); put("limit", if (completedTurnOnly) 1 else 30)
            put("itemsView", "full"); put("sortDirection", "desc")
            cursor?.let { put("cursor", it) }
        }).getOrElse { return Result.failure(it) }.obj()
        val data = page.a("data")
            ?: return Result.failure(IllegalStateException("Codex 没有返回有效的历史分页。"))
        for (turn in data) {
            turns.add(turn.obj() ?: return Result.failure(IllegalStateException("Codex 返回了无效的历史轮次。")))
        }
        cursor = page.str("nextCursor")
    } while (!completedTurnOnly && cursor != null && ++pages < 4)
    return Result.success(CodexHistorySnapshot(response, thread, turns))
}

/** Loads the chat's turns (without loading the thread in Codex: reading needs no subscription). On [worker]. */
internal suspend fun CodexChatBackend.reload(
    id: String,
    restoreChoices: Boolean = false,
    completedTurnId: String? = null,
    retryAfterLiveUpdate: Boolean = true,
): CodexHistoryReload {
    val focus = historyFocus
    val target = transcript
    if (attachedId != id || focus.id != id) return CodexHistoryReload.NOT_APPLIED
    // The completed-turn refresh reads one page only. It must not supplant a full history load.
    if (completedTurnId != null && latestHistoryRead?.let {
            it.inFlight && it.full && it.focus === focus && it.transcript === target
        } == true) return CodexHistoryReload.NOT_APPLIED
    val ticket = CodexHistoryRead(focus, target, full = completedTurnId == null)
    latestHistoryRead = ticket
    val result = try {
        readHistory(id, restoreChoices, completedTurnId, ticket)
    } finally {
        ticket.inFlight = false
    }
    if (result == CodexHistoryReload.LIVE_ADVANCED && ticket.full && retryAfterLiveUpdate) {
        ticket.inFlight = true // Keep priority over a one-page completion read until the retry starts.
        // The selection's caller can show the live rows immediately. Try a new full read once,
        // not the single-turn reconciliation, so initial history is not silently truncated.
        backendScope.launch(worker) {
            ticket.inFlight = false
            if (latestHistoryRead === ticket && historyFocus === focus && transcript === target) {
                reload(id, restoreChoices, retryAfterLiveUpdate = false)
            }
        }
    }
    return result
}

private suspend fun CodexChatBackend.readHistory(
    id: String,
    restoreChoices: Boolean,
    completedTurnId: String?,
    ticket: CodexHistoryRead,
): CodexHistoryReload {
    fun superseded(): CodexHistoryReload? = when {
        latestHistoryRead !== ticket || historyFocus !== ticket.focus || attachedId != id || transcript !== ticket.transcript ->
            CodexHistoryReload.NOT_APPLIED
        transcript.historyLifecycleRevision != ticket.lifecycle -> CodexHistoryReload.LIVE_ADVANCED
        else -> null
    }
    val modelRevisionAtStart = modelSelectionRevision.get()
    val nativeRevisionAtStart = nativeControlsRevision
    val binding = try {
        client.captureLocalBinding(id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        superseded()?.let { return it }
        Log.w(TAG, "Codex reload bind failed for $id: ${failure.message}", failure)
        _conversationError.value = "无法连接此会话的 Codex 实例：${conciseCodexError(failure.message)}"
        return CodexHistoryReload.NOT_APPLIED
    }
    superseded()?.let { return it }
    val (readResponse, read, turns) = readCodexHistorySnapshot(id, completedTurnOnly = completedTurnId != null) { method, params ->
        client.rpc(method, params, binding = binding)
    }.getOrElse { error ->
        superseded()?.let { return it }
        Log.w(TAG, "Codex history read failed for $id: ${error.message}", error)
        _conversationError.value = "无法加载此聊天：${conciseCodexError(error.message)}"
        return CodexHistoryReload.NOT_APPLIED
    }
    superseded()?.let { return it }
    val active = read.o("status").str("type") == "active"
    if (completedTurnId != null && (active || transcript.isTurnActive)) return CodexHistoryReload.NOT_APPLIED
    // Turn metadata reads disk or crosses the bridge. The worker can deliver live events meanwhile.
    val meta = client.turnsMeta(id, binding).getOrNull()
    superseded()?.let { return it }
    if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) {
        _conversationError.value = "Codex 服务实例已变化，请重新加载会话。"
        return CodexHistoryReload.NOT_APPLIED
    }
    val settings = JsonObject(read + readResponse)
    superseded()?.let { return it }
    if (nativeControlsRevision == nativeRevisionAtStart) rememberCodexSessionControls(id, settings, binding)
    recordSessionSettings(id, settings, fromSettings = false, binding = binding)
    if (completedTurnId != null) {
        if (transcript.isTurnActive) return CodexHistoryReload.NOT_APPLIED
        val completed = turns.singleOrNull()?.takeIf { it.str("id") == completedTurnId }
        if (completed == null || !transcript.mergeCompletedTurn(completed)) {
            return reload(id)
        }
        meta?.get(completedTurnId)?.let { transcript.applyMeta(mapOf(completedTurnId to it)) }
    } else {
        transcript.loadHistory(turns.asReversed(), active)
        meta?.let { transcript.applyMeta(it) }
    }
    transcript.model = read.str("model")
    if (restoreChoices && nativeControlsRevision == nativeRevisionAtStart) {
        // Current thread settings take precedence over historical turn metadata.
        // Preserve any next-turn choice that has not yet been dispatched.
        val last = turns.firstNotNullOfOrNull { t -> t.str("id")?.let { meta?.get(it) }?.takeIf { it.model != null } }
        if (modelSelectionRevision.get() == modelRevisionAtStart && modelRevisionAtStart == submittedControls.first) {
            (read.str("model") ?: readResponse.str("model") ?: last?.model)?.takeIf { it.isNotBlank() }?.let { _selectedModelId.value = it }
        }
        _efforts.value = modelEfforts[_selectedModelId.value].orEmpty()
    }
    if (active) running.add(id) else running.remove(id)
    val catalogUpdated = updateThreadSummary(id, read, binding)
    if (!catalogUpdated) conversationCatalog.publish()
    // A reconnect can finish this selection before its original read returns.
    val finishesSelection = ticket.full && historyFocus === ticket.focus && loadingHistory === ticket.focus
    if (finishesSelection) loadingHistory = null
    ticket.inFlight = false
    emitNow()
    if (finishesSelection && historyFocus === ticket.focus) _isLoadingConversation.value = false
    refreshQueue(id)
    // Optional feature discovery must not block chat history or mark it as failed.
    if (completedTurnId == null) backendScope.launch(worker) {
        if (historyFocus === ticket.focus && attachedId == id && !_goalBusy.value) readGoal(id)
    }
    return if (catalogUpdated) CodexHistoryReload.TRANSCRIPT_AND_CATALOG else CodexHistoryReload.TRANSCRIPT_ONLY
}

internal suspend fun CodexChatBackend.loadMessagesImpl(id: String): List<ChatMessage> {
    val origin = defaultAccountScope()
    val binding = try { client.captureLocalBinding(id) } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) { return emptyList() }

    if (binding == null && origin != defaultAccountScope()) return emptyList()
    // Android only renders the native items here, including the original image
    // previews, review/tool rows and per-turn telemetry. Rust owns the local read.
    val turns: List<JsonObject>
    val meta: Map<String, CodexTurnMeta>
    if (binding != null) {
        val key = ai.antigem.data.session.SessionKey(binding.profile, ai.antigem.data.session.ProviderId.CODEX, id)
        val response = client.sessionClient(binding).nativeAction(key, "thread/history/export").getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            return emptyList()
        }.obj() ?: return emptyList()
        val owner = response.o("key")
        if (owner.str("provider") != "codex" || owner.str("profile") != key.profile ||
            owner.str("conversationId") != id || !RustCodexRuntime.isActiveBinding(application, binding)) return emptyList()
        turns = response.a("turns")?.map { it.obj() ?: return emptyList() } ?: return emptyList()
        meta = CodexBridgeClient.parseTurnsMeta(response)
    } else {
        // An unmanaged remote bridge may not implement the v2 Codex export.
        val response = client.rpc("thread/turns/list", buildJsonObject {
            put("threadId", id); put("limit", 100); put("itemsView", "full"); put("sortDirection", "desc")
        }).getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            return emptyList()
        }
        turns = response.obj().a("data").orEmpty().mapNotNull { it.obj() }.asReversed()
        if (origin != defaultAccountScope()) return emptyList()
        meta = client.turnsMeta(id).getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            emptyMap()
        }
        if (origin != defaultAccountScope()) return emptyList()
    }
    return CodexTranscript(id, application).also {
        it.loadHistory(turns, active = false)
        if (meta.isNotEmpty()) it.applyMeta(meta)
    }.toChatMessages(id, emptySet(), null)
}
