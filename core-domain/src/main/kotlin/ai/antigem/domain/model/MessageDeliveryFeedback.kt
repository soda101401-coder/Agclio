package ai.antigem.domain.model

/** Feedback for a user bubble, not a transport receipt or turn state. */
sealed interface MessageDeliveryFeedback {
    data object Pending : MessageDeliveryFeedback
    data object Accepted : MessageDeliveryFeedback
    /** Visible only through its canonical row, even if that row is later removed. */
    data object Echoed : MessageDeliveryFeedback
    data class NotSent(val canRetry: Boolean = false) : MessageDeliveryFeedback
    data object Unconfirmed : MessageDeliveryFeedback
}
