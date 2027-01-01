package com.agclio.data.session

private fun receiptParts(vararg parts: String) =
    parts.joinToString("|") { "${it.length}:$it" }

/** The bridge connection generation may change during observation, without a new native request. */
fun SessionRunOwner.alertReceiptKey(kind: String, nativeIdentity: String): String =
    receiptParts(kind, host.scope, key.profile, key.provider.wire, key.conversationId, nativeIdentity)

internal fun SessionSnapshot.approvalAlertIdentity(approval: ApprovalItem): String {
    // ACP RPC request IDs can be reused after a turn. For the other providers
    // native approval IDs / step IDs identify the request for their native owner.
    val turn = if (key.provider == ProviderId.ACP || key.provider == ProviderId.CODEX)
        runState.activeTurnId.orEmpty() else ""
    return receiptParts(
        canonicalMeta.runtimeId.orEmpty(),
        canonicalMeta.ownerGeneration.orEmpty(),
        canonicalMeta.executionId.orEmpty(),
        turn,
        approval.kind,
        approval.requestId,
    )
}
