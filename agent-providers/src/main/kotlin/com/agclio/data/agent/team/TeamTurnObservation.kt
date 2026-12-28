package com.agclio.data.agent.team

import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.RunPhase
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.SessionSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private fun SessionMessage.stepIndex(): Long? = ((meta as? JsonObject)?.get("stepIndex") as? JsonPrimitive)?.longOrNull
private fun SessionMessage.clientMessageId(): String? {
    val m = meta as? JsonObject
    return m.text("clientMessageId")?.takeIf(String::isNotBlank) ?: (m?.get("tags") as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { tag -> tag.startsWith("client_msg:") } }
        ?.firstOrNull()?.removePrefix("client_msg:")?.takeIf(String::isNotBlank)
}

/** Completion is the native Rust receipt, never the generic idle flag or a truncated summary. */
internal fun TeamNativeOwner.nativeTeamReceipt(snapshot: SessionSnapshot): Pair<String, TeamSessionStatus>? {
    if (!dotSnapshotBelongs(snapshot)) return null
    val receipt = (snapshot.nativeExt as? JsonObject)?.get("teamTurnReceipt") as? JsonObject ?: return null
    if (receipt.text("runtimeId") != runtimeId || receipt.text("generation") != generation) return null
    val id = receipt.text("turnId")?.takeIf(String::isNotBlank) ?: return null
    val status = when (receipt.text("status")) {
        "COMPLETED" -> TeamSessionStatus.COMPLETED
        "FAILED" -> TeamSessionStatus.FAILED
        "CANCELLED" -> TeamSessionStatus.CANCELLED
        else -> return null
    }
    return id to status
}

internal fun teamObservedText(snapshot: SessionSnapshot, baseline: SessionSnapshot, turnId: String?, terminal: Boolean): String {
    val messages = snapshot.messages
    return when (snapshot.key.provider.wire) {
        "agy" -> {
            val old = baseline.messages.mapTo(hashSetOf()) { it.id }
            val user = messages.lastOrNull { it.role == "user" &&
                (if (turnId != null) it.clientMessageId() == turnId else it.id !in old) } ?: return ""
            val start = user.stepIndex() ?: return ""
            val end = messages.filter { it.role == "user" }.mapNotNull { it.stepIndex() }
                .filter { it > start }.minOrNull() ?: Long.MAX_VALUE
            messages.filter { it.role == "assistant" && (!terminal || !it.streaming) &&
                (it.stepIndex()?.let { index -> index > start && index < end } == true) }
                .sortedBy { it.stepIndex() }
                .map { it.text.trim() }.filter(String::isNotEmpty).joinToString("\n\n")
        }
        "codex" -> {
            val active = turnId ?: snapshot.runState.activeTurnId ?: return ""
            val candidates = messages.filter { it.role == "assistant" && it.turnId == active && it.text.isNotBlank() &&
                (!terminal || !it.streaming) }
            val final = candidates.lastOrNull { (it.meta as? JsonObject).text("phase") == "final_answer" }
                ?: candidates.lastOrNull { (it.meta as? JsonObject)?.get("replyFinal") == JsonPrimitive(true) }
                ?: candidates.lastOrNull { (it.meta as? JsonObject).text("phase") != "commentary" }
            if (terminal) final?.text.orEmpty() else (final ?: candidates.lastOrNull())?.text.orEmpty()
        }
        else -> ""
    }
}

internal fun teamObservedPhase(snapshot: SessionSnapshot): TeamSessionStatus? = when (snapshot.runState.phase) {
    RunPhase.RUNNING -> TeamSessionStatus.RUNNING
    RunPhase.WAITING_APPROVAL -> if (snapshot.runState.statusText == "waitingOnUserInput" || snapshot.pendingApprovals.any {
        it.kind == "ask_question" || it.kind.contains("requestUserInput", ignoreCase = true) ||
            it.title.contains("AskUserQuestion", ignoreCase = true)
    }) TeamSessionStatus.WAITING_INPUT else TeamSessionStatus.WAITING_APPROVAL
    RunPhase.CANCELLING -> TeamSessionStatus.CANCEL_REQUESTED
    else -> null
}

/** Shared client-side observation of the existing v2 projection, not a second native state machine. */
internal class TeamTurnObservation(
    private val client: AgclioSessionClient,
    private val owner: TeamNativeOwner,
    private val live: () -> Boolean,
    private val isolatedDot: Boolean = false,
) {
    private val key = com.agclio.data.session.SessionKey(owner.profile,
        com.agclio.data.session.ProviderId.entries.single { it.wire == owner.provider }, owner.conversationId)
    private val headers = owner.dotHeaders()
    private var lastObserved: SessionSnapshot? = null

    suspend fun <T> withDotExecution(
        expectedOwner: TeamNativeOwner,
        current: () -> Boolean,
        onUpdate: suspend (DotGroupExecutionUpdate) -> Unit,
        run: suspend () -> T,
    ): T {
        if (owner != expectedOwner || !live()) return run()
        // A queued send runs alongside awaitNextTurn. Capture the display baseline before it
        // can dispatch, then use this exact snapshot for native observation instead of a second GET.
        val result = client.snapshot(key, headers)
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val initial = result.getOrNull()?.takeIf { current() && live() && owner.dotSnapshotBelongs(it) }
            ?: return run()
        val projection = client.dotExecutionProjection(owner, initial, headers, { current() && live() }, onUpdate)
        return withContext(DotExecutionBinding(this, initial, projection)) { run() }
    }

    suspend fun observe(
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit,
        onSnapshot: suspend (SessionSnapshot) -> Unit = {},
        begin: (suspend () -> String?)? = null,
    ): NativeTeamOutcome = coroutineScope {
        if (!live()) return@coroutineScope NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
        val dotExecution = currentCoroutineContext()[DotExecutionBinding]?.takeIf { it.observer === this@TeamTurnObservation }
        val projection = dotExecution?.projection
        try {
            val now = dotExecution?.initial ?: client.snapshot(key, headers).getOrThrow()
            val baseline = if (begin == null) lastObserved ?: now else now
            fun belongs(s: SessionSnapshot) = live() && owner.dotSnapshotBelongs(s) &&
                s.bridgeEpoch == baseline.bridgeEpoch && s.revision >= baseline.revision
            if (!belongs(now)) return@coroutineScope NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
            val previous = owner.nativeTeamReceipt(baseline)?.first
            var expected: String? = null
            var launchOnce = begin
            var lastText = ""
            var result: NativeTeamOutcome? = null
            repeat(2) {
                if (result != null) return@repeat
                val stream = client.openStream(key, extraHeaders = headers)
                stream.use {
                    val resync = MutableStateFlow(false)
                    val watch = launch(start = CoroutineStart.UNDISPATCHED) { stream.resyncRequests.collect { resync.value = true } }
                    try {
                        launchOnce?.let { start ->
                            launchOnce = null
                            expected = start()
                            update(TeamSessionStatus.RUNNING)
                        }
                        combine(stream.snapshot, stream.disconnect, resync) { snapshot, disconnected, gap ->
                            Triple(snapshot, disconnected, gap)
                        }.first { (snapshot, disconnected, gap) ->
                            if (snapshot != null && belongs(snapshot)) {
                                onSnapshot(snapshot)
                                val receipt = owner.nativeTeamReceipt(snapshot)?.takeIf { (id, _) ->
                                    id != previous && (expected == null || id == expected)
                                }
                                projection?.accept(snapshot) {
                                    receipt == null && disconnected == null && !gap &&
                                        stream.disconnect.value == null && !resync.value
                                }
                                val text = teamObservedText(snapshot, baseline, receipt?.first ?: expected, receipt != null)
                                if (text.isNotBlank() && text != lastText && (!isolatedDot || receipt != null)) {
                                    lastText = text
                                    onText(text)
                                }
                                if (receipt != null) {
                                    lastObserved = snapshot
                                    result = NativeTeamOutcome(receipt.second, text.ifBlank { snapshot.runState.error.orEmpty() })
                                    return@first true
                                }
                                teamObservedPhase(snapshot)?.let { update(it) }
                            }
                            disconnected != null || gap || !live() || (snapshot != null && !belongs(snapshot))
                        }
                    } finally {
                        watch.cancel()
                        projection?.revoke()
                    }
                }
            }
            if (result == null) projection?.reconcile()
            // On confirmed completion the Rust receipt already includes the tools committed
            // by that turn. They were projected above before returning the native outcome.
            result ?: NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED, lastText)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED, failure.message.orEmpty())
        }
    }
}

