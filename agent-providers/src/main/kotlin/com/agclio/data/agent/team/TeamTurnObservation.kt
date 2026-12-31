package com.agclio.data.agent.team

import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.RunPhase
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.SessionSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
    if (receipt.text("runtimeId") != runtimeId) return null
    if (provider == "acp") {
        if (executionId == null || receipt.text("executionId") != executionId) return null
    } else if (receipt.text("generation") != generation) return null
    val id = receipt.text("turnId")?.takeIf(String::isNotBlank) ?: return null
    // ACP publishes its native receipt before sealing the streaming messages.
    // Consume it after the original turn is settled, not between those deltas.
    if (provider == "acp" && snapshot.runState.activeTurnId == id) return null
    val status = when (receipt.text("status")) {
        "COMPLETED" -> TeamSessionStatus.COMPLETED
        "FAILED" -> TeamSessionStatus.FAILED
        "CANCELLED" -> TeamSessionStatus.CANCELLED
        else -> return null
    }
    return id to status
}

/** Exact ACP driver failure is not a native completion. */
internal fun TeamNativeOwner.acpUnconfirmedOutcome(snapshot: SessionSnapshot, expected: String): String? {
    if (provider != "acp" || !dotSnapshotBelongs(snapshot) || snapshot.runState.activeTurnId == expected) return null
    val ext = snapshot.nativeExt as? JsonObject
    val failure = ext?.get("lastPromptFailure") as? JsonObject
    val nativeResult = ext?.get("lastPromptResult") as? JsonObject
    val exactFailure = failure.text("turnId") == expected && failure.text("executionId") == executionId
    val unknownStop = nativeResult.text("turnId") == expected &&
        nativeResult.text("stopReason") !in setOf("end_turn", "cancelled", "max_tokens", "max_turn_requests", "refusal")
    return when {
        exactFailure -> failure.text("message") ?: ""
        unknownStop -> ""
        else -> null
    }
}

/** A visible native assistant item, not tool output or a synthetic turn summary. */
data class DotNativeAssistantMessage(
    val sessionId: String,
    val turnId: String,
    val itemId: String,
    val text: String,
    val streaming: Boolean,
    val terminalReply: Boolean,
    val profile: String,
    val provider: String,
    val withdrawn: Boolean = false,
    // Only a native explicit public-progress marker permits an alert before the final turn receipt.
    val publicIntermediate: Boolean = false,
    // Explicit native final-answer phase; not inferred from the absence of progress.
    val publicAnswer: Boolean = false,
)

internal class DotNativeAssistantUpdates(
    val observationOnly: Boolean = false,
    val publish: suspend (DotNativeAssistantMessage) -> Unit,
) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DotNativeAssistantUpdates>
}

private fun codexVisibleItems(snapshot: SessionSnapshot, turnId: String, terminal: Boolean) =
    snapshot.messages.filter { it.role == "assistant" && it.turnId == turnId && it.text.isNotBlank() &&
        (!terminal || !it.streaming) && (it.meta as? JsonObject).text("itemType") != "plan" }

private fun codexFinalItem(candidates: List<SessionMessage>) =
    candidates.lastOrNull { (it.meta as? JsonObject).text("phase") == "final_answer" }
        ?: candidates.lastOrNull { (it.meta as? JsonObject)?.get("replyFinal") == JsonPrimitive(true) }
        ?: candidates.lastOrNull { (it.meta as? JsonObject).text("phase") != "commentary" }

/** Only providers with a proven native item boundary adopt this lane. */
internal fun nativeAssistantItems(snapshot: SessionSnapshot, turnId: String?, terminal: Boolean): List<DotNativeAssistantMessage> {
    if (snapshot.key.provider.wire != "codex" || turnId == null) return emptyList()
    val candidates = codexVisibleItems(snapshot, turnId, terminal).filter {
        val meta = it.meta as? JsonObject
        meta.text("itemType") == "agentMessage" || meta.text("phase") in setOf("commentary", "partial_answer", "final_answer")
    }
    val final = if (terminal) codexFinalItem(candidates)?.id else null
    return candidates.map { DotNativeAssistantMessage(snapshot.key.conversationId, turnId, it.id,
        it.text, it.streaming, it.id == final, snapshot.key.profile, snapshot.key.provider.wire,
        publicIntermediate = (it.meta as? JsonObject).text("phase") == "commentary",
        publicAnswer = (it.meta as? JsonObject).text("phase") == "final_answer") }
}

/** Identity/revision based publication, including replay after reconnect. */
internal class DotNativeAssistantObservations {
    private var lastRevision = Long.MIN_VALUE
    private val published = mutableMapOf<List<String>, DotNativeAssistantMessage>()
    private fun identity(item: DotNativeAssistantMessage) = listOf(item.profile,item.provider,item.sessionId,item.turnId,item.itemId)
    private fun changes(snapshot: SessionSnapshot, items: List<DotNativeAssistantMessage>, withdrawAttempts: Boolean = false): List<DotNativeAssistantMessage> {
        if (snapshot.revision < lastRevision) return emptyList()
        lastRevision = snapshot.revision
        val updates = items.filter { published.put(identity(it),it) != it }
        if (!withdrawAttempts) return updates
        // DSH explicitly removes abandoned speculative attempts from its native snapshot.
        // A committed message must never be removed by this mechanism.
        val present = snapshot.messages.mapTo(hashSetOf()) { it.id }
        val withdrawn = published.values.filter { it.streaming && it.itemId !in present }
        withdrawn.forEach { published.remove(identity(it)) }
        return updates + withdrawn.map { it.copy(streaming = false, withdrawn = true) }
    }
    fun changes(snapshot: SessionSnapshot, turnId: String?, terminal: Boolean): List<DotNativeAssistantMessage> =
        changes(snapshot, nativeAssistantItems(snapshot, turnId, terminal))

    /** A provider with both stable and missing IDs retains exactly one legacy text lane. */
    fun project(snapshot: SessionSnapshot, rows: List<SessionMessage>, terminal: Boolean,
        legacyText: String, separator: String = "\n", turnId: String? = null): DotNativeTextProjection {
        if (snapshot.revision < lastRevision) return DotNativeTextProjection(emptyList(), null, legacyText)
        val candidates = rows.filter { it.role == "assistant" && it.text.isNotBlank() }
        val reliable = candidates.filter { reliableNativeAssistant(snapshot.key.provider.wire, it) }
        val reliableIds = reliable.mapTo(hashSetOf()) { it.id }
        val final = if (terminal) candidates.lastOrNull() else null
        val updates = changes(snapshot, reliable.map { item ->
            DotNativeAssistantMessage(snapshot.key.conversationId, item.turnId ?: turnId.orEmpty(), item.id,
                item.text, item.streaming, item.id == final?.id, snapshot.key.profile, snapshot.key.provider.wire,
                publicIntermediate = when (snapshot.key.provider.wire) {
                    "agy" -> (item.meta as? JsonObject)?.get("notifyUser") == JsonPrimitive(true)
                    "claude" -> (item.meta as? JsonObject)?.get("claudePublicIntermediate") == JsonPrimitive(true)
                    else -> false
                })
        }, withdrawAttempts = snapshot.key.provider.wire == "dsh")
        val fallback = if (reliable.isEmpty() && published.isEmpty()) legacyText
            else candidates.filter { it.id !in reliableIds }.joinToString(separator) { it.text }
        val summary = if (terminal && final != null && final.id in reliableIds) final.text else fallback
        return DotNativeTextProjection(updates, fallback, summary)
    }
}

internal data class DotNativeTextProjection(val changes: List<DotNativeAssistantMessage>, val fallback: String?, val summary: String)

internal fun reliableNativeAssistant(provider: String, message: SessionMessage): Boolean {
    val meta = message.meta as? JsonObject
    if (message.id.isBlank()) return false
    return when (provider) {
        "acp" -> message.turnId != null && message.id != "acp-live" && message.id != "acp-live-${message.turnId}"
        "agy" -> meta?.get("notifyUser") == JsonPrimitive(true) && message.stepIndex() != null
        "opencode" -> meta.text("nativeMessageId") == message.id
        "claude" -> meta?.get("claudeNativeAssistant") == JsonPrimitive(true) &&
            meta.text("nativeMessageId") == message.id
        "dsh" -> message.turnId != null && message.id.startsWith("dsh-reply-${message.turnId}-") &&
            (meta.text("dshAttempt") != null || meta.text("type") in setOf("assistant/message", "message/assistant"))
        else -> false
    }
}

/** Native Claude SDK emits the complete assistant envelope during a multi-tool
 * turn. Stream frame UUIDs and subagent content are not public message IDs. */
internal fun claudePublicAssistantRows(snapshot: SessionSnapshot, before: Map<String, String>): List<SessionMessage> =
    snapshot.messages.filter { row ->
        val meta = row.meta as? JsonObject
        row.role == "assistant" && !row.streaming && meta?.get("claudeNativeAssistant") == JsonPrimitive(true) &&
            meta.text("parentToolUseId") == null && meta.text("parent_tool_use_id") == null &&
            (row.id !in before || (!reliableNativeAssistant("claude", row) && before[row.id] != row.text))
    }.map { row -> row.copy(turnId = (row.meta as? JsonObject).text("nativeTurnId")) }

private fun agyObservedRows(snapshot: SessionSnapshot, baseline: SessionSnapshot, turnId: String?, terminal: Boolean): List<SessionMessage> {
    val messages = snapshot.messages
    val old = baseline.messages.mapTo(hashSetOf()) { it.id }
    val user = messages.lastOrNull { it.role == "user" &&
        (if (turnId != null) it.clientMessageId() == turnId else it.id !in old) } ?: return emptyList()
    val start = user.stepIndex() ?: return emptyList()
    val end = messages.filter { row ->
        row.role == "user" && (row.meta as? JsonObject)?.get("tags").let { tags ->
            (tags as? JsonArray)?.none { it == JsonPrimitive("agclio:steer") } != false
        }
    }.mapNotNull { it.stepIndex() }
        .filter { it > start }.minOrNull() ?: Long.MAX_VALUE
    return messages.filter { it.role == "assistant" && (!terminal || !it.streaming) &&
        (it.stepIndex()?.let { index -> index > start && index < end } == true) }.sortedBy { it.stepIndex() }
}

internal fun teamObservedText(snapshot: SessionSnapshot, baseline: SessionSnapshot, turnId: String?, terminal: Boolean): String {
    val messages = snapshot.messages
    return when (snapshot.key.provider.wire) {
        "agy" -> agyObservedRows(snapshot, baseline, turnId, terminal).map { it.text.trim() }.filter(String::isNotEmpty).joinToString("\n\n")
        "codex" -> {
            val active = turnId ?: snapshot.runState.activeTurnId ?: return ""
            val candidates = codexVisibleItems(snapshot, active, terminal)
            if (terminal) codexFinalItem(candidates)?.text.orEmpty() else candidates.joinToString("\n\n") { it.text }
        }
        "acp" -> {
            val active = turnId ?: snapshot.runState.activeTurnId ?: return ""
            messages.filter { it.role == "assistant" && it.turnId == active && it.text.isNotBlank() &&
                (!terminal || !it.streaming) }.joinToString("\n") { it.text }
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
    client: AgclioSessionClient,
    private val owner: TeamNativeOwner,
    private val live: () -> Boolean,
    private val terminalTextOnly: Boolean = false,
) {
    private val key = com.agclio.data.session.SessionKey(owner.profile,
        com.agclio.data.session.ProviderId.entries.single { it.wire == owner.provider }, owner.conversationId)
    val feed = TeamTurnFeed(client, key, live, owner.dotHeaders())
    private var lastObserved: SessionSnapshot? = null

    fun discardCompletedSnapshot() { lastObserved = null }

    suspend fun observe(
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit,
        onSnapshot: suspend (SessionSnapshot) -> Unit = {},
        begin: (suspend () -> String?)? = null,
    ): NativeTeamOutcome {
        if (!live()) return NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
        return try {
            val now = feed.initialSnapshot()
            val baseline = if (begin == null) lastObserved ?: now else now
            fun belongs(s: SessionSnapshot) = live() && owner.dotSnapshotBelongs(s) &&
                s.bridgeEpoch == baseline.bridgeEpoch && s.revision >= baseline.revision
            if (!belongs(now)) return NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
            val previous = owner.nativeTeamReceipt(baseline)?.first
            var expected: String? = null
            var lastText = ""
            val nativeUpdates = currentCoroutineContext()[DotNativeAssistantUpdates]?.takeIf { owner.provider in setOf("codex", "acp", "agy") }
            val nativeObservations = DotNativeAssistantObservations()
            var lastFallback = ""
            feed.observe(begin = begin?.let { start ->
                suspend {
                    expected = start()
                    update(TeamSessionStatus.RUNNING)
                    null
                }
            }) consume@ { frame ->
                val snapshot = frame.snapshot
                if (snapshot != null && belongs(snapshot)) {
                    onSnapshot(snapshot)
                    val receipt = owner.nativeTeamReceipt(snapshot)?.takeIf { (id, _) ->
                        id != previous && (expected == null || id == expected)
                    }
                    frame.project(terminal = receipt != null)
                    val receiptTurn = receipt?.first ?: expected
                    val turn = receiptTurn ?: snapshot.runState.activeTurnId
                        ?.takeUnless { it == baseline.runState.activeTurnId }
                    var text = if (nativeUpdates != null && !nativeUpdates.observationOnly && owner.provider != "agy" && turn == null) ""
                        else teamObservedText(snapshot, baseline, receiptTurn, receipt != null)
                    if (nativeUpdates != null && owner.provider == "codex") {
                        nativeObservations.changes(snapshot, turn, receipt != null).forEach { nativeUpdates.publish(it) }
                        if (!nativeUpdates.observationOnly && text.isNotBlank()) lastText = text
                    } else if (nativeUpdates != null) {
                        val rows = when (owner.provider) {
                            "agy" -> agyObservedRows(snapshot, baseline, receiptTurn, receipt != null)
                            "acp" -> snapshot.messages.filter { turn != null && it.turnId == turn && (receipt == null || !it.streaming) }
                            else -> emptyList()
                        }
                        val projection = nativeObservations.project(snapshot, rows, receipt != null, text, "\n\n", receiptTurn)
                        projection.changes.forEach { nativeUpdates.publish(it) }
                        if (!nativeUpdates.observationOnly) {
                            projection.fallback?.let { if (it != lastFallback) { lastFallback = it; onText(it) } }
                            text = projection.summary
                            if (text.isNotBlank()) lastText = text
                        }
                    }
                    if ((nativeUpdates == null || nativeUpdates.observationOnly) &&
                        text.isNotBlank() && text != lastText && (!terminalTextOnly || receipt != null)) {
                        lastText = text
                        onText(text)
                    }
                    if (receipt != null) {
                        lastObserved = snapshot
                        return@consume TeamTurnFeed.Decision.Settled(
                            NativeTeamOutcome(receipt.second, text.ifBlank { snapshot.runState.error.orEmpty() }),
                        )
                    }
                    val unconfirmed = expected?.let { owner.acpUnconfirmedOutcome(snapshot, it) }
                    if (unconfirmed != null) {
                        frame.project(terminal = true)
                        lastObserved = snapshot
                        return@consume TeamTurnFeed.Decision.Settled(NativeTeamOutcome(
                            TeamSessionStatus.UNCONFIRMED, lastText.ifBlank { unconfirmed }))
                    }
                    teamObservedPhase(snapshot)?.let { update(it) }
                }
                if (frame.disconnected != null || frame.gap || !live() || (snapshot != null && !belongs(snapshot)))
                    TeamTurnFeed.Decision.Reconnect
                else TeamTurnFeed.Decision.Await
            } ?: NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED, lastText)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED, failure.message.orEmpty())
        }
    }
}
