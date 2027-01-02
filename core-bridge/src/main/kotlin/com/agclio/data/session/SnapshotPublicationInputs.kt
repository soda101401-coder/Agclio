package com.agclio.data.session

/** A reducer's immutable values remain shared on a textual token update.
 * These are all inputs of catalogAuthority/catalogSignature; revision, text,
 * run-state and usage are not catalog identity. Focus is checked separately. */
internal fun SessionSnapshot.sameCatalogSignatureInputs(other: SessionSnapshot): Boolean =
    key == other.key && bridgeEpoch == other.bridgeEpoch &&
        canonicalMeta.runtimeId == other.canonicalMeta.runtimeId &&
        canonicalMeta.cwd == other.canonicalMeta.cwd &&
        configOptions === other.configOptions && nativeExt === other.nativeExt

/** Non-blocking interaction requests come strictly from Rust canonicalMeta. */
internal fun SessionSnapshot.sameNativeInteractionInputs(other: SessionSnapshot): Boolean =
    canonicalMeta.nonBlockingInteractions == other.canonicalMeta.nonBlockingInteractions

/** Cumulative usage comes strictly from Rust usage + canonical usageProjection. */
internal fun SessionSnapshot.sameNativeUsageInputs(other: SessionSnapshot): Boolean =
    acceptedUsageProjection() == other.acceptedUsageProjection()
