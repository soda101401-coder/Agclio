package com.agclio.data.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/** Both surfaces come from one authoritative snapshot, never from UI-invented state. */
internal fun SessionSnapshot.nativeInteractionRequests(): List<ApprovalItem> {
    canonicalMeta.nonBlockingInteractions?.let { projected ->
        return projected.map { it.copy(nonBlockingInteraction = true) }
    }
    val raw = (nativeExt as? JsonObject)?.get("interactionRequests") as? JsonArray ?: return emptyList()
    val decoded = raw.mapNotNull { element ->
        runCatching { SessionRuntimeJson.decodeFromJsonElement<ApprovalItem>(element) }.getOrNull()
            ?.takeIf { it.requestId.isNotBlank() && it.kind.isNotBlank() }
            ?.copy(nonBlockingInteraction = true)
    }
    // Blocking records have their own authority. Never admit ambiguous IDs from metadata.
    val blockingIds = pendingApprovals.mapTo(hashSetOf()) { it.requestId }
    val counts = decoded.groupingBy { it.requestId }.eachCount()
    return decoded.filter { it.requestId !in blockingIds && counts[it.requestId] == 1 }
}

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
