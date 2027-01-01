package com.agclio.data.session

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

@Serializable
data class SessionSnapshot(
    val key: SessionKey,
    val bridgeEpoch: Long = 0L,
    val revision: Long = 0L,
    val messages: List<SessionMessage> = emptyList(),
    val runState: RunState = RunState(),
    val contextState: ContextWindowState = ContextWindowState(),
    val usage: UsageSummary = UsageSummary(),
    val pendingApprovals: List<ApprovalItem> = emptyList(),
    val configOptions: List<ConfigOption> = emptyList(),
    val slashCommands: List<SlashCommand> = emptyList(),
    val canonicalMeta: SessionCanonicalMeta = SessionCanonicalMeta(),
    val nativeExt: JsonElement = JsonNull,
    val updatedAtMs: Long = 0L,
    val plans: List<SessionPlan> = emptyList(),
    val subagents: List<SessionSubagent> = emptyList(),
    @Transient val observedReply: ObservedReply? = null,
    /** Explicitly incomplete presentation. Never use this as a full history read. */
    val historyWindow: HistoryWindow? = null,
)

/** Event timestamps from the same bridge generation only. Never start a clock on history load. */
data class ObservedReply(val startedAtMs: Long, val firstMessage: Int)

internal fun SessionSnapshot.applyRunState(
    event: SessionEventEnvelope,
    next: RunState,
    epochChanged: Boolean
): SessionSnapshot {
    val terminal = (next.phase == RunPhase.IDLE || next.phase == RunPhase.ERROR) && next.activeTurnId == null
    val observed = observedReply.takeUnless { epochChanged }
    if (!terminal) {
        val begin = next.phase == RunPhase.STARTING || next.phase == RunPhase.RUNNING
        val previousIdle = runState.phase == RunPhase.IDLE || runState.phase == RunPhase.ERROR
        val changedTurn = next.activeTurnId != null && runState.activeTurnId != null &&
            next.activeTurnId != runState.activeTurnId
        val start = when {
            !begin -> observed
            !previousIdle && !changedTurn -> observed
            event.tsMs > 0L -> ObservedReply(event.tsMs, messages.size)
            else -> null
        }
        return copy(revision = event.revision, runState = next, observedReply = start, updatedAtMs = event.tsMs)
    }

    val markAborted = next.phase == RunPhase.ERROR
    val duration = observed?.takeIf { event.tsMs > it.startedAtMs }?.let { event.tsMs - it.startedAtMs }
    val replyIndex = if (observed == null || duration == null) null else {
        (messages.lastIndex downTo observed.firstMessage).firstOrNull { index ->
            val message = messages[index]
            message.role == "assistant" && message.text.isNotBlank() && !message.isReplyFragment &&
                (runState.activeTurnId == null || message.turnId == null || message.turnId == runState.activeTurnId)
        }
    }
    val sealedMessages = messages.mapIndexed { index, msg ->
        val result = if (msg.streaming) {
            val nextMeta = if (markAborted) {
                mergeJson(msg.meta, buildJsonObject { put("aborted", JsonPrimitive(true)) })
            } else msg.meta
            msg.copy(streaming = false, meta = nextMeta, updatedAtMs = event.tsMs)
        } else msg
        if (index == replyIndex) result.copy(observedDurationMs = duration) else result
    }
    return copy(
        revision = event.revision,
        runState = next,
        messages = sealedMessages,
        pendingApprovals = emptyList(),
        canonicalMeta = canonicalMeta.copy(compacting = false),
        observedReply = null,
        updatedAtMs = event.tsMs,
    )
}

internal val SessionMessage.isReplyFragment: Boolean
    get() = ((meta as? JsonObject)?.get("replyFinal") as? JsonPrimitive)?.content == "false"

/** Older cached snapshots have turn IDs but no per-item final marker. Never merge their text. */
internal fun SessionSnapshot.codexReplyFooters(projected: List<ChatMessage>): List<ChatMessage> {
    if (runState.activeTurnId.isNullOrBlank() && messages.size == projected.size &&
        messages.all { msg ->
            msg.role != "assistant" || msg.turnId.isNullOrBlank() ||
                (msg.meta as? JsonObject)?.get("replyFinal") is JsonPrimitive
        }
    ) {
        return projected
    }
    val seen = HashSet<String>()
    val active = runState.activeTurnId
    var result: MutableList<ChatMessage>? = null
    for (index in projected.indices.reversed()) {
        val message = projected[index]
        val turn = message.nativeTurnId?.takeIf { it.isNotBlank() } ?: continue
        if (message.role != MessageRole.ASSISTANT || message.isReplyFragment) continue
        val toolOnly = message.content.isBlank() && message.toolCalls.isNotEmpty()
        if (!toolOnly && message.content.isBlank()) continue
        if (toolOnly || turn == active || !seen.add(turn)) {
            if (result == null) result = projected.toMutableList()
            result[index] = message.copy(isReplyFragment = true, responseDurationMs = null)
        }
    }
    return result ?: projected
}
