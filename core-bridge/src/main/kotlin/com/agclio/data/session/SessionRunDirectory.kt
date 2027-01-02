package com.agclio.data.session

import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.AgentRunPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.catch
import com.agclio.domain.model.Conversation
import kotlinx.serialization.json.*

/** Opaque routing identity. Never use it as a UI label or a replacement native session ID. */
data class SessionRunHost(val scope: String, val generation: String?)
data class SessionRunOwner(val key: SessionKey, val host: SessionRunHost)
data class ScopedSessionRun(val owner: SessionRunOwner, val snapshot: AgentRunSnapshot, val revision: Long = 0L, val bridgeEpoch: Long = 0L,
    val linkedOperation: LinkedVoiceOperation? = null, val liveTransport: Boolean = true) {
    /** Loss of observation cannot attest live work or complete a turn. Keep
     * the last real terminal receipt, and make previously active rows honest. */
    fun withoutLiveTransport(): ScopedSessionRun {
        val observed = snapshot
        val retainedOperation = linkedOperation?.takeUnless { it.active }
        val stale = if (observed.phase.isActive) AgentRunSnapshot(
            conversationId = observed.conversationId,
            agent = observed.agent,
            displayName = observed.displayName,
            phase = AgentRunPhase.RECONNECTING,
            label = AgentRunPhase.RECONNECTING.defaultLabel(),
            startedAtMs = observed.startedAtMs,
            updatedAtMs = observed.updatedAtMs,
            nativeFeedbackAtMs = observed.nativeFeedbackAtMs,
            turnId = observed.turnId,
            nativeTerminalReceipt = observed.nativeTerminalReceipt,
        ) else observed.copy(foregroundActive = null, allTasksIdle = null,
            backgroundTaskCount = null, backgroundTaskSummary = null,
            pendingApprovalCount = null, pendingInputCount = null, attentionRequestIds = emptyList())
        return copy(snapshot = stale, linkedOperation = retainedOperation, liveTransport = false)
    }
}

data class RunDirectoryObservation(val rows: List<SessionSnapshot>, val liveTransport: Boolean)

/** Immutable catalog rows captured on the native owner's coroutine before projection. */
data class SessionRunCatalogSnapshot(
    val profile: String,
    val provider: ProviderId,
    val conversations: List<Conversation>,
)

/** The last accepted directory belongs to this exact flow collection. A
 * reconnecting transport preserves observations, not live claims. A changed
 * profile/host/auth route cancels the collection and starts with no rows. */
internal fun Flow<List<SessionSnapshot>>.recoverRunDirectory(
    backoffMs: (Int) -> Long = { computeFullJitterBackoffMs(it) },
    retryable: (Throwable) -> Boolean,
): Flow<RunDirectoryObservation> = flow {
    var last = emptyList<SessionSnapshot>()
    var consecutiveFailures = 0
    this@recoverRunDirectory.map { rows ->
        last = rows
        consecutiveFailures = 0
        RunDirectoryObservation(rows, liveTransport = true)
    }.retryWhen { error, _ ->
        if (error is CancellationException || !retryable(error)) false
        else {
            emit(RunDirectoryObservation(last, liveTransport = false))
            delay(backoffMs(consecutiveFailures))
            consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(10)
            true
        }
    }.catch { error ->
        if (error is CancellationException) throw error
        emit(RunDirectoryObservation(last, liveTransport = false))
    }.collect { emit(it) }
}

/** One current-profile directory; native IDs are not globally unique. */
data class SessionRunDirectory(
    val profile: String = "",
    val hosts: Map<ProviderId, SessionRunHost> = emptyMap(),
    private val observations: List<ScopedSessionRun> = emptyList(),
    val catalogKeys: Set<SessionKey> = emptySet(),
) {
    val runs: Map<SessionRunOwner, AgentRunSnapshot> = observations.asSequence()
        .filter { (owner, snapshot) -> isCurrent(owner) && owner.key.conversationId == snapshot.conversationId }
        .groupBy { it.owner }.mapValues { (_, rows) ->
            // Prefer an observed live epoch over a disconnected cache. Within
            // that epoch only a newer native revision wins; on an exact tie
            // a still-live focus is stronger evidence than a stale directory.
            val epoch = (rows.firstOrNull { it.liveTransport } ?: rows.first()).bridgeEpoch
            rows.filter { it.bridgeEpoch == epoch }
                .maxWith(compareBy<ScopedSessionRun> { it.revision }.thenBy { it.liveTransport }).snapshot
        }
    /** The directory is the only collapsed-card authority. No focused chat messages are inserted. */
    fun linkedOperation(source: SessionSnapshot?): LinkedVoiceOperation? {
        val key = source?.key ?: return null
        val runtime = source.canonicalMeta.runtimeId ?: return null
        if (key.profile != profile || hosts[key.provider] == null) return null
        return observations.asSequence()
            .filter { isCurrent(it.owner) && it.owner.key.provider == ProviderId.CODEX }
            .groupBy { it.owner }.values.asSequence()
            .map { rows -> rows.filter { it.bridgeEpoch == rows.first().bridgeEpoch }.maxBy { it.revision } }
            .mapNotNull { it.linkedOperation }
            .filter { it.worker != key && it.source == key && it.sourceRuntimeId == runtime &&
                it.sourceEpoch == source.bridgeEpoch }
            .maxWithOrNull(compareBy<LinkedVoiceOperation> { it.submittedAtMs }.thenBy { it.sourceRevision })
    }

    fun withLiveObservations(rows: List<ScopedSessionRun>): SessionRunDirectory =
        copy(observations = rows + observations)
    fun owner(conversation: Conversation): SessionRunOwner? =
        hosts[conversation.toProviderId()]?.let { SessionRunOwner(SessionKey(profile, conversation.toProviderId(), conversation.id), it) }
    fun isCurrent(owner: SessionRunOwner): Boolean = owner.key.profile == profile && hosts[owner.key.provider] == owner.host
    operator fun get(owner: SessionRunOwner): AgentRunSnapshot? = runs[owner]
    operator fun get(conversation: Conversation): AgentRunSnapshot? = owner(conversation)?.let { runs[it] }?.let { if (it.agent == conversation.agent) it else it.copy(agent = conversation.agent) }
}

/** Compact, bounded Rust operation receipt, not a second operation lifecycle. */
data class LinkedVoiceStep(val id: String, val name: String, val status: String, val result: String?)
data class LinkedVoiceArtifact(val messageId: String, val name: String, val path: String?, val resourceId: String?)
data class LinkedVoiceOperation(
    val worker: SessionKey,
    val source: SessionKey,
    val sourceRuntimeId: String,
    val workerRuntimeId: String,
    val generation: String,
    val bridgeEpoch: Long,
    val accountEpoch: String,
    val transactionId: String,
    val operationName: String,
    val sourceEpoch: Long,
    val sourceRevision: Long,
    val workerTurnId: String?,
    val phase: String,
    val lastStep: LinkedVoiceStep?,
    val result: String?,
    val artifacts: List<LinkedVoiceArtifact>,
    val submittedAtMs: Long,
    val sourceGeneration: String?,
    val sourceAccountEpoch: String?,
) {
    val active: Boolean get() = phase in setOf("submitting", "accepted", "running", "waitingApproval", "cancelling")
    fun sameOwner(other: LinkedVoiceOperation): Boolean =
        worker == other.worker && source == other.source && sourceRuntimeId == other.sourceRuntimeId &&
            workerRuntimeId == other.workerRuntimeId && generation == other.generation &&
            bridgeEpoch == other.bridgeEpoch && accountEpoch == other.accountEpoch &&
            sourceEpoch == other.sourceEpoch && sourceRevision == other.sourceRevision &&
            sourceGeneration == other.sourceGeneration && sourceAccountEpoch == other.sourceAccountEpoch && transactionId == other.transactionId
    fun owns(snapshot: SessionSnapshot): Boolean =
        snapshot.key == worker && snapshot.bridgeEpoch == bridgeEpoch &&
            snapshot.canonicalMeta.runtimeId == workerRuntimeId &&
            snapshot.canonicalMeta.ownerGeneration == generation &&
            snapshot.toLinkedVoiceOperation()?.let(::sameOwner) == true
}

fun SessionSnapshot.toLinkedVoiceOperation(): LinkedVoiceOperation? {
    if (key.provider != ProviderId.CODEX) return null
    val op = canonicalMeta.linkedVoiceOperation ?: return null
    if (op.sourceKey.profile != key.profile || op.sourceKey == key) return null
    if (op.workerRuntimeId != canonicalMeta.runtimeId || op.bridgeEpoch != bridgeEpoch) return null
    return LinkedVoiceOperation(
        worker = key,
        source = op.sourceKey,
        sourceRuntimeId = op.sourceRuntimeId,
        workerRuntimeId = op.workerRuntimeId,
        generation = op.generation,
        bridgeEpoch = bridgeEpoch,
        accountEpoch = op.accountEpoch,
        transactionId = op.transactionId,
        operationName = op.operationName,
        sourceEpoch = op.sourceEpoch,
        sourceRevision = op.sourceRevision,
        workerTurnId = op.workerTurnId,
        phase = op.phase,
        lastStep = op.lastStep?.let { LinkedVoiceStep(it.id, it.name, it.status, it.result) },
        result = op.result,
        artifacts = op.artifacts.map { LinkedVoiceArtifact(it.messageId, it.name, it.path, it.resourceId) },
        submittedAtMs = op.submittedAtMs,
        sourceGeneration = op.sourceGeneration,
        sourceAccountEpoch = op.sourceAccountEpoch,
    )
}
