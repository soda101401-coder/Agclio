package ai.antigem.data.agent.codex

/** Only server-reported fields; absence must never be inferred from the app's preference. */
data class CodexEffectivePermission(
    val threadId: String,
    val profileId: String?,
    val approvalPolicy: String?,
    val sandboxType: String?
)
