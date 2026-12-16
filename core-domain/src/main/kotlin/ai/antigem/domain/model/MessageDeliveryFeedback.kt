package ai.antigem.domain.model

/** Feedback for a user bubble, not a transport receipt or turn state. */
sealed interface MessageDeliveryFeedback {
    data class NotSent(val canRetry: Boolean = false) : MessageDeliveryFeedback
    data object Unconfirmed : MessageDeliveryFeedback
}
