package ai.antigem.data.session

/** In-process dispatch state for one draft already promoted to its exact native session. */
internal class FirstNativeDraftReceipt(initialTxnId: String) {
    enum class Claim { RETRY, NEXT_TURN, SCOPE_CHANGED, IN_FLIGHT, UNCONFIRMED }
    private enum class Phase { IN_FLIGHT, DEFINITIVELY_UNSENT, ACCEPTED, UNKNOWN }
    private var txnId = initialTxnId
    private var phase = Phase.IN_FLIGHT

    @Synchronized fun claim(requestTxnId: String, sameScope: Boolean): Claim = when (phase) {
        Phase.IN_FLIGHT -> Claim.IN_FLIGHT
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
