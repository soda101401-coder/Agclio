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
    val hub = (nativeExt as? JsonObject)?.get("agyHub") as? JsonObject ?: return null
    return AgySupplementOwner(key, bridgeEpoch, hub.text("runtimeId") ?: return null, hub.text("generation") ?: return null)
}

/** No timeouts, inference from prompt text, or generic idle-based completion. */
internal fun SessionSnapshot.agySupplementDelivery(
    owner: AgySupplementOwner, exactId: String, previous: SupplementDelivery?,
): SupplementDelivery? {
    if (agySupplementOwner() != owner) return previous
    val ext = nativeExt as? JsonObject ?: return previous
    val queueObserved = (ext["agyQueueObservedEpoch"] as? JsonPrimitive)?.longOrNull == bridgeEpoch
    val rows = (ext["agyQueuedSlots"] as? JsonArray).orEmpty()
    if (queueObserved && rows.any { (it as? JsonObject)?.text("clientMessageId") == exactId })
        return SupplementDelivery.QUEUED
    val receipt = nativeTerminalReceipt()
    val marker = ext["agySupplementTerminalUnqueued"] as? JsonObject
    if (receipt?.turnId == exactId && marker?.text("turnId") == exactId &&
        marker.text("runtimeId") == owner.runtime && marker.text("generation") == owner.generation &&
        queueObserved && ext["agyQueueComplete"] == JsonPrimitive(true) &&
        rows.all { (it as? JsonObject)?.text("clientMessageId")?.let { id -> id != exactId } == true }) {
        // If canonical echo is present, the existing transcript merger settles it, not this receipt.
        val echoed = messages.any { msg ->
            val meta = msg.meta as? JsonObject
            msg.role == "user" && (meta?.text("clientMessageId") == exactId ||
                (meta?.get("tags") as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull == "client_msg:$exactId" })
        }
        if (!echoed) return SupplementDelivery.UNCONFIRMED
    }
    // A formerly queued input may have been consumed. Its delivery remains unconfirmed
    // until a native echo, and a sparse queue snapshot cannot prove disappearance.
    if (previous == SupplementDelivery.QUEUED && queueObserved &&
        ext["agyQueueComplete"] == JsonPrimitive(true) &&
        rows.all { (it as? JsonObject)?.text("clientMessageId") != null })
        return SupplementDelivery.WAITING_FOR_AGENT
    return previous
}
