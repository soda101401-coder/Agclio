package com.agclio.data.session

/** In-process dispatch state for one draft already promoted to its exact native session. */
internal class FirstNativeDraftReceipt(initialTxnId: String) {
    enum class Claim { RETRY, NEXT_TURN, SCOPE_CHANGED, IN_FLIGHT, UNCONFIRMED }
    private enum class Phase { IN_FLIGHT, DEFINITIVELY_UNSENT, ACCEPTED, UNKNOWN }
    private var txnId = initialTxnId
    private var phase = Phase.IN_FLIGHT

    @Synchronized fun claim(requestTxnId: String, sameScope: Boolean, activeNativeTurnConfirmed: Boolean = false): Claim = when (phase) {
        // A different intent may use the already proven native turn. This is
        // not a retry of the first transaction and must not change its receipt.
        Phase.IN_FLIGHT -> if (requestTxnId != txnId && sameScope && activeNativeTurnConfirmed)
            Claim.NEXT_TURN else Claim.IN_FLIGHT
        Phase.ACCEPTED -> Claim.NEXT_TURN
        Phase.UNKNOWN -> if (requestTxnId == txnId) Claim.UNCONFIRMED else Claim.NEXT_TURN
        Phase.DEFINITIVELY_UNSENT -> if (!sameScope) Claim.SCOPE_CHANGED else {
            txnId = requestTxnId
            phase = Phase.IN_FLIGHT
            Claim.RETRY
        }
    }

    @Synchronized fun settle(id: String, accepted: Boolean, definitivelyUnsent: Boolean) {
        if (phase != Phase.IN_FLIGHT || txnId != id) return
        phase = when {
            accepted -> Phase.ACCEPTED
            definitivelyUnsent -> Phase.DEFINITIVELY_UNSENT
            else -> Phase.UNKNOWN
        }
    }

    @Synchronized fun requiresOnlineResolution(requestTxnId: String?): Boolean =
        phase == Phase.IN_FLIGHT || phase == Phase.DEFINITIVELY_UNSENT ||
            (phase == Phase.UNKNOWN && requestTxnId == txnId)
}
