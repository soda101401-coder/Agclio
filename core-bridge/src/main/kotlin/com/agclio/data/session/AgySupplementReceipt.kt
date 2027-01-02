package com.agclio.data.session

import com.agclio.domain.model.SupplementDelivery

/** Exact native AGY owner captured when the user submits a supplement. */
internal data class AgySupplementOwner(val key: SessionKey, val epoch: Long, val runtime: String, val generation: String)

internal fun SessionSnapshot.agySupplementOwner(): AgySupplementOwner? {
    if (key.provider != ProviderId.AGY) return null
    val hub = canonicalMeta.chatChrome?.agyHubOwner ?: return null
    return AgySupplementOwner(
        key,
        bridgeEpoch,
        hub.runtimeId?.takeIf(String::isNotBlank) ?: return null,
        hub.generation?.takeIf(String::isNotBlank) ?: return null,
    )
}

/**
 * The AGY send ACK acknowledges admission only; it has no invocation ID.
 * Display the native pending queue only on a positive exact-ID observation
 * projected by Rust in CanonicalChatChrome.
 */
internal fun SessionSnapshot.agySupplementDelivery(
    owner: AgySupplementOwner, exactId: String,
): SupplementDelivery {
    if (agySupplementOwner() != owner) return SupplementDelivery.UNCONFIRMED
    return if (canonicalMeta.chatChrome?.agyQueuedClientIds?.contains(exactId) == true)
        SupplementDelivery.QUEUED
    else SupplementDelivery.UNCONFIRMED
}
