package ai.antigem.data.agent.acp

/** Evidence from a live built-in ACP session, not an installed CLI or a cached login. */
internal data class OpenCodeTeamEvidence(
    val runtimeId: String?,
    val directory: String,
    val nativeSessionId: String,
    val modelId: String,
    val connected: Boolean,
    val completed: Boolean,
) {
    fun matches(runtimeId: String, directory: String): Boolean =
        connected && completed && nativeSessionId.isNotBlank() && modelId.isNotBlank() &&
            this.runtimeId == runtimeId && this.directory == directory
}
