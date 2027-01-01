package com.agclio.data.session

import kotlinx.serialization.json.JsonObject

/** A reducer's immutable values remain shared on a textual token update.
 * These are all inputs of catalogAuthority/catalogSignature; revision, text,
 * run-state and usage are not catalog identity. Focus is checked separately. */
internal fun SessionSnapshot.sameCatalogSignatureInputs(other: SessionSnapshot): Boolean =
    key == other.key && bridgeEpoch == other.bridgeEpoch &&
        canonicalMeta.runtimeId == other.canonicalMeta.runtimeId &&
        canonicalMeta.cwd == other.canonicalMeta.cwd &&
        configOptions === other.configOptions && nativeExt === other.nativeExt

/** Non-blocking interaction requests come from Rust canonicalMeta when present, falling back to legacy nativeExt. */
internal fun SessionSnapshot.sameNativeInteractionInputs(other: SessionSnapshot): Boolean {
    val a = canonicalMeta.nonBlockingInteractions
    val b = other.canonicalMeta.nonBlockingInteractions
    if (a != null || b != null) return a == b
    return nativeExt === other.nativeExt ||
        (nativeExt as? JsonObject)?.get("interactionRequests") ==
            (other.nativeExt as? JsonObject)?.get("interactionRequests")
}

/** The session accounting projection trusts a store-issued usage receipt only
 * for its exact scope/revision. Receipt mint or invalidation may arrive without
 * changing the usage/nativeExt object, and must still republish the summary.
 * Old bridges keep their existing native-ext cost comparison. */
internal fun SessionSnapshot.sameNativeUsageInputs(other: SessionSnapshot): Boolean =
    acceptedUsageProjection() == other.acceptedUsageProjection() && (nativeExt === other.nativeExt ||
        (messages === other.messages &&
            (nativeExt as? JsonObject)?.get("cost") == (other.nativeExt as? JsonObject)?.get("cost")))
