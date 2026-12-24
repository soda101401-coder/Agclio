package ai.antigem.data.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/** Both surfaces come from one authoritative snapshot, never from UI-invented state. */
internal fun SessionSnapshot.nativeInteractionRequests(): List<ApprovalItem> {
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
internal fun SessionSnapshot.projectInteractionRequests(previous: List<ApprovalItem> = emptyList()): List<ApprovalItem> {
    val oldNative = previous.filter { it.nonBlockingInteraction }.associateBy { it.requestId }
    return pendingApprovals + nativeInteractionRequests().map { request ->
        oldNative[request.requestId]?.takeIf { it == request } ?: request
    }
}
