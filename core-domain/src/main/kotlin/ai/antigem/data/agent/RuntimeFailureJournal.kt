package ai.antigem.data.agent

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A diagnostic is not a receipt. In particular, do not retry UNKNOWN or SAVE. */
enum class RuntimeFailureStage { SEND, UNKNOWN, RUN, SAVE }

data class RuntimeFailure(
    val id: Long,
    val stage: RuntimeFailureStage,
    val source: String,
    val code: String,
    val timestamp: Long,
    val sequence: Int?,
)

// Do not copy prompt text, paths, server replies, identifiers, credentials or arbitrary vendor codes.
private val knownCode = Regex("""\b(EXDEV|ENOSPC|EACCES|EPERM|ENOENT|EROFS|ENOMEM|ECONNRESET|ECONNREFUSED|ETIMEDOUT|EPIPE|SESSION_CHANGED|ACCOUNT_QUOTA|UNAUTHORIZED|RATE_LIMITED)\b""")
fun runtimeFailureCode(message: String?, code: String? = null): String {
    val excerpt = message.orEmpty().take(4096)
    return knownCode.find(code.orEmpty().take(128))?.value ?: knownCode.find(excerpt)?.value
        ?: when {
            excerpt.contains("timeout", true) || excerpt.contains("timed out", true) -> "TIMEOUT"
            excerpt.contains("未连接") -> "NOT_CONNECTED"
            excerpt.contains("余额不足") || excerpt.contains("quota", true) -> "QUOTA"
            else -> "UNKNOWN"
        }
}

/** Owned by one backend. Only normalized metadata may cross this boundary, not a raw payload. */
class RuntimeFailureJournal {
    private var serial = 0L
    private val latest = MutableStateFlow<Map<String, RuntimeFailure>>(emptyMap())
    val entries = latest.asStateFlow()
    private val claimed = mutableSetOf<Long>()
    private data class SeenFailure(val id: Long, val reportedBySubmission: Boolean)
    private val seen = linkedMapOf<String, MutableMap<RuntimeFailureStage, SeenFailure>>()

    /** Capture before staging an optimistic bubble; forwarding observers do not start a turn. */
    @Synchronized fun submissionCheckpoint(): Long = serial

    @Synchronized fun beginTurn(session: String) {
        seen.remove(session)
    }

    /** Current-state providers can only prove a failure after we saw the same turn running. */
    @Synchronized fun observeTransition(session: String, before: AgentRunSnapshot?, after: AgentRunSnapshot) {
        if (before == null || !before.isActive || after.phase != AgentRunPhase.FAILED ||
            before.conversationId.isBlank() || before.conversationId != after.conversationId ||
            before.agent != after.agent || after.updatedAtMs < before.updatedAtMs ||
            (before.startedAtMs != null && after.startedAtMs != null && before.startedAtMs != after.startedAtMs)
        ) return
        val observedTurn = before.turnId?.takeIf(String::isNotBlank)
        val failedTurn = after.turnId?.takeIf(String::isNotBlank)
        // Reconnecting can describe only the transport while the latest transcript is still historical.
        if (before.phase == AgentRunPhase.RECONNECTING && (observedTurn == null || observedTurn != failedTurn)) return
        if (observedTurn != null && failedTurn != null && observedTurn != failedTurn) return

        beginTurn(session)
        report(session, RuntimeFailureStage.RUN, "runState:${before.phase}→FAILED", runtimeFailureCode(after.notice))
    }

    @Synchronized fun report(
        session: String, stage: RuntimeFailureStage, source: String, code: String, sequence: Int? = null,
        submissionCheckpoint: Long? = null,
    ) {
        if (session !in seen && seen.size >= 32) seen.remove(seen.keys.first())
        val stages = seen.getOrPut(session) { mutableMapOf() }
        val previous = stages[stage]
        if (previous != null) {
            if (submissionCheckpoint == null) return
            // A native event reported this same stage while the submit was in flight.
            // Allow only one explicit attempt to consume that event, not later retries.
            if (!previous.reportedBySubmission && previous.id > submissionCheckpoint) {
                stages[stage] = previous.copy(reportedBySubmission = true)
                return
            }
        }
        val failure = RuntimeFailure(++serial, stage, source, code, System.currentTimeMillis(), sequence)
        stages[stage] = SeenFailure(failure.id, reportedBySubmission = submissionCheckpoint != null)
        val copy = LinkedHashMap(latest.value)
        copy.remove(session)?.let { claimed.remove(it.id) }
        if (copy.size >= 32) copy.remove(copy.keys.first())?.let { claimed.remove(it.id) }
        copy[session] = failure
        latest.value = copy
    }

    /** A recreated view can still show the diagnostic without raising the notice again. */
    @Synchronized fun claim(session: String, failure: RuntimeFailure): Boolean =
        latest.value[session] == failure && claimed.add(failure.id)

    @Synchronized fun dismiss(session: String, failure: RuntimeFailure) {
        if (latest.value[session] != failure) return
        latest.value = latest.value - session
        claimed.remove(failure.id)
    }

    @Synchronized fun clear() {
        latest.value = emptyMap()
        seen.clear()
        claimed.clear()
    }
}

/** Recover the original draft without also emitting the generic "not sent" notice. */
interface AgentRuntimeFailureBackend {
    val runtimeFailures: RuntimeFailureJournal
    fun sendWithDiagnostics(content: String, recoverDraft: (String) -> Unit, onAccepted: (String) -> Unit): Boolean
}
