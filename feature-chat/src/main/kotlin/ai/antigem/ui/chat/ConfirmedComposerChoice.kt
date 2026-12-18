package ai.antigem.ui.chat

/** The newest release is independent of the one native write currently being confirmed. */
internal data class ConfirmedComposerChoice(
    val target: String,
    val inFlight: String?,
    val securityScope: ai.antigem.data.agent.AgentControlScope? = null,
) {
    fun select(choice: String): ConfirmedComposerChoice =
        copy(target = choice, inFlight = inFlight ?: choice)

    fun complete(choice: String, accepted: Boolean): ConfirmedComposerChoice? {
        if (inFlight != choice) return this
        return when {
            target != choice -> copy(inFlight = target)
            accepted -> copy(inFlight = null)
            else -> null
        }
    }

    fun observe(selected: String?, stillOffered: Boolean = true): ConfirmedComposerChoice? =
        takeUnless { inFlight == null && (target == selected || !stillOffered) }
}
