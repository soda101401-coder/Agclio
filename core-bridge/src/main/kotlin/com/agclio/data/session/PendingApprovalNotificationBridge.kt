package com.agclio.data.session

/**
 * Lightweight bridge allowing `core-bridge` backends (such as [RustAgentChatBackend])
 * to notify `agent-providers` of live blocking approvals without inverting module dependencies.
 */
object PendingApprovalNotificationBridge {
    enum class Decision {
        ALLOW_ONCE,
        REJECT,
    }

    data class PendingApprovalEntry(
        val conversationId: String,
        val requestId: String,
        val alertIdentity: String,
        val title: String,
        val preview: String?,
        val allowChoiceId: String?,
        val rejectChoiceId: String?,
        val resolve: suspend (Decision) -> Boolean,
    )

    @Volatile
    var onPendingApprovalsChanged: ((scopeKey: String, entries: List<PendingApprovalEntry>) -> Unit)? = null

    fun publish(scopeKey: String, entries: List<PendingApprovalEntry>) {
        onPendingApprovalsChanged?.invoke(scopeKey, entries)
    }
}
