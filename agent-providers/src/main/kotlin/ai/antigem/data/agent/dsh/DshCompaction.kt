package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.JsonObject

internal val DSH_COMPACTION_COMPLETED_EVENTS = setOf(
    "context/compacted", "compaction/applied", "session/compacted",
    "compaction/end", "compaction/completed", "compaction/done",
    "context/compaction-completed", "context/compaction-done"
)

internal val DSH_COMPACTION_INTERRUPTED_EVENTS = setOf(
    "compaction/failed", "compaction/error", "compaction/cancelled",
    "compaction/canceled", "context/compaction-failed"
)

internal val DSH_COMPACTION_FINISHED_EVENTS = DSH_COMPACTION_COMPLETED_EVENTS + DSH_COMPACTION_INTERRUPTED_EVENTS

internal fun JsonObject.dshCompactionBeforeTokens(): Int? =
    (int("beforeTokens") ?: int("tokensBefore") ?: int("previousTokens"))?.takeIf { it >= 0 }

internal fun JsonObject.dshCompactionAfterTokens(): Int? =
    (int("afterTokens") ?: int("tokensAfter") ?: int("newTokens") ?: int("remainingTokens"))?.takeIf { it >= 0 }

internal fun dshCompactionBlock(type: String, seq: Int, time: Long, data: JsonObject): StructuredBlock.CompactionEvent {
    val status = when (type) {
        in DSH_COMPACTION_COMPLETED_EVENTS -> ExecutionState.SUCCESS
        "compaction/cancelled", "compaction/canceled" -> ExecutionState.CANCELED
        else -> ExecutionState.FAILED
    }
    val summary = data.str("summary") ?: data.str("message")
        ?: (data["error"] as? JsonObject)?.str("message")
    return StructuredBlock.CompactionEvent(
        id = "dsh-compaction-$seq",
        sequence = seq,
        timestampMs = time,
        status = status,
        nativeEventId = seq.toString(),
        summary = summary.orEmpty().trim(),
        beforeTokens = data.dshCompactionBeforeTokens(),
        afterTokens = data.dshCompactionAfterTokens()
    )
}
