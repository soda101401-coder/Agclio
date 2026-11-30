package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import kotlinx.serialization.json.JsonObject

/** Only server-reported fields; absence must never be inferred from the app's preference. */
data class CodexEffectivePermission(
    val threadId: String,
    val profileId: String?,
    val approvalPolicy: String?,
    val sandboxType: String?
) {
    companion object {
        fun parse(threadId: String, raw: JsonObject?, fromSettings: Boolean): CodexEffectivePermission? {
            if (threadId.isBlank() || raw == null) return null
            val profile = raw.o("activePermissionProfile").str("id")?.takeIf { it.isNotBlank() }
            val approval = raw.str("approvalPolicy")?.takeIf { it.isNotBlank() }
                ?: raw.o("approvalPolicy")?.let { "granular" }
            val sandbox = raw.o(if (fromSettings) "sandboxPolicy" else "sandbox").str("type")
                ?.takeIf { it.isNotBlank() }
            if (profile == null && approval == null && sandbox == null) return null
            return CodexEffectivePermission(threadId, profile, approval, sandbox)
        }
    }
}
