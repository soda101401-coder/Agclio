package com.agclio.data.session

import com.agclio.domain.model.SupplementDelivery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Exact native AGY owner captured when the user submits a supplement. */
internal data class AgySupplementOwner(val key: SessionKey, val epoch: Long, val runtime: String, val generation: String)

private fun JsonObject.text(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

internal fun SessionSnapshot.agySupplementOwner(): AgySupplementOwner? {
    if (key.provider != ProviderId.AGY) return null
    canonicalMeta.chatChrome?.let { chrome ->
        val hub = chrome.agyHubOwner ?: return null
        return AgySupplementOwner(key, bridgeEpoch,
            hub.runtimeId?.takeIf(String::isNotBlank) ?: return null,
            hub.generation?.takeIf(String::isNotBlank) ?: return null)
    }
    // Compatibility with bridges predating CanonicalChatChrome. A present
    // canonical projection (including absent values) is never overridden.
    val hub = (nativeExt as? JsonObject)?.get("agyHub") as? JsonObject ?: return null
    return AgySupplementOwner(key, bridgeEpoch, hub.text("runtimeId") ?: return null, hub.text("generation") ?: return null)
}

/**
 * The AGY send ACK acknowledges admission only; it has no invocation ID.
 * Display the native pending queue only on a positive exact-ID observation.
 * Otherwise receiving is unconfirmed, not a failure or proof of queue removal.
 * Canonical exact echo is settled by the existing transcript merger.
 */
internal fun SessionSnapshot.agySupplementDelivery(
    owner: AgySupplementOwner, exactId: String,
): SupplementDelivery {
    if (agySupplementOwner() != owner) return SupplementDelivery.UNCONFIRMED
    canonicalMeta.chatChrome?.let { chrome ->
        return if (chrome.agyQueuedClientIds?.contains(exactId) == true) SupplementDelivery.QUEUED
        else SupplementDelivery.UNCONFIRMED
    }
    // Old bridge only. Rust now verifies the native queue slot, owner, and epoch.
    val ext = nativeExt as? JsonObject ?: return SupplementDelivery.UNCONFIRMED
    val queueObserved = (ext["agyQueueObservedEpoch"] as? JsonPrimitive)?.longOrNull == bridgeEpoch
    val rows = (ext["agyQueuedSlots"] as? JsonArray).orEmpty()
    return if (queueObserved && rows.any { (it as? JsonObject)?.text("clientMessageId") == exactId })
        SupplementDelivery.QUEUED
    else SupplementDelivery.UNCONFIRMED
}
