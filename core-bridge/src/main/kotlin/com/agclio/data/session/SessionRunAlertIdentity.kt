package com.agclio.data.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private fun receiptParts(vararg parts: String) =
    parts.joinToString("|") { "${it.length}:$it" }

/** The bridge connection generation may change during observation, without a new native request. */
fun SessionRunOwner.alertReceiptKey(kind: String, nativeIdentity: String): String =
    receiptParts(kind, host.scope, key.profile, key.provider.wire, key.conversationId, nativeIdentity)

internal fun SessionSnapshot.approvalAlertIdentity(approval: ApprovalItem): String {
    val ext = nativeExt as? JsonObject
    fun scalar(objectValue: JsonObject?, name: String) = (objectValue?.get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
    val ownerName = when (key.provider) {
        ProviderId.AGY -> "agyHub"
        ProviderId.CODEX -> "codexOwner"
        ProviderId.CLAUDE -> "claudeOwner"
        ProviderId.DSH -> "dshOwner"
        else -> ""
    }
    val owner = ext?.get(ownerName) as? JsonObject
    val execution = scalar(ext, "executionId")
    // ACP RPC request IDs can be reused after a turn. For the other providers
    // native approval IDs / step IDs identify the request for their native owner.
    val turn = if (key.provider == ProviderId.ACP || key.provider == ProviderId.CODEX)
        runState.activeTurnId.orEmpty() else ""
    return receiptParts(
        scalar(ext, "runtimeId").ifBlank { scalar(ext, "openCodeRuntimeId") }.ifBlank { canonicalMeta.runtimeId.orEmpty() },
        scalar(owner, "generation"), execution, turn,
        approval.kind, approval.requestId,
    )
}
