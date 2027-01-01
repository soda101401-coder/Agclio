package com.agclio.data.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Both surfaces come from one authoritative Rust snapshot, never from UI-invented state. */
internal fun SessionSnapshot.nativeInteractionRequests(): List<ApprovalItem> =
    canonicalMeta.nonBlockingInteractions.orEmpty().map { it.copy(nonBlockingInteraction = true) }

/** Preserve exact UI DTO identity only within an already-confirmed key + bridge epoch. */
fun SessionSnapshot.projectInteractionRequests(previous: List<ApprovalItem> = emptyList()): List<ApprovalItem> {
    val oldNative = previous.filter { it.nonBlockingInteraction }.associateBy { it.requestId }
    return pendingApprovals + nativeInteractionRequests().map { request ->
        oldNative[request.requestId]?.takeIf { it == request } ?: request
    }
}

/** Only Rust can declare a native record non-blocking. */
fun ApprovalItem.blocksComposer(): Boolean {
    val native = payload as? JsonObject
    val presentation = native?.get("presentation") as? JsonObject
    return !nonBlockingInteraction && presentation?.get("isBlocking") != JsonPrimitive(false) &&
        native?.get("isBlocking") != JsonPrimitive(false)
}

internal fun SessionSnapshot.sameInteractionScope(other: SessionSnapshot): Boolean =
    key == other.key && bridgeEpoch == other.bridgeEpoch && canonicalMeta.runtimeId == other.canonicalMeta.runtimeId

internal fun SessionSnapshot.withInteractionIdentities(
    published: List<ApprovalItem>,
    sameScope: Boolean,
): SessionSnapshot {
    if (!sameScope) return if (pendingApprovals.isEmpty()) this else copy(pendingApprovals = pendingApprovals.map { it.copy() })
    if (pendingApprovals === published) return this
    if (pendingApprovals == published) return copy(pendingApprovals = published)
    val confirmed = published.groupBy { it.requestId }
    val retained = pendingApprovals.map { incoming ->
        confirmed[incoming.requestId]?.singleOrNull()?.takeIf { it == incoming } ?: incoming
    }
    return copy(pendingApprovals = retained)
}
