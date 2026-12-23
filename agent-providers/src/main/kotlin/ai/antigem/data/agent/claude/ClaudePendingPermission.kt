package ai.antigem.data.agent.claude

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A permission prompt (`can_use_tool`) waiting for the user. */
data class ClaudePendingPermission(
    val requestId: String,
    val toolUseId: String,
    val toolName: String,
    val input: JsonObject,
    val suggestions: JsonArray?,
    val reason: String?,
    val blockedPath: String?,
)

/** Minimal type namespace preserved for callers referencing `ClaudeTranscript.PendingPermission` / `CacheInfo`. */
object ClaudeTranscript {
    typealias PendingPermission = ClaudePendingPermission

    data class CacheInfo(
        val anchorMs: Long,
        val ttlMs: Long,
        val recacheTokens: Long,
        val compacted: Boolean = false,
    )
}
