package ai.antigem.ui.chat

/** Live state for an inline `/btw` side question branched off the active conversation. */
data class SideQuestionState(
    val parentConversationId: String,
    val sideCascadeId: String? = null,
    val question: String,
    val answer: String = "",
    val isRunning: Boolean = true,
    val error: String? = null,
    val toolCallCount: Int = 0,
)

/** OAuth/verification issue surfaced by AGY sign-in flows. */
data class AgyLoginIssue(
    val message: String,
    val verificationUrl: String? = null,
)
