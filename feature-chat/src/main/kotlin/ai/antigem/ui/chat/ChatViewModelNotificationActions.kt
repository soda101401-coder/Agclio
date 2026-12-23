package ai.antigem.ui.chat

import ai.antigem.domain.model.MessageRole
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles quick actions dispatched from the live-update / island notification bar
 * (Stop, Allow Once, Reject) uniformly across Native, ACP, and Paseo conversations.
 */
internal fun ChatViewModel.stopConversationFromNotificationImpl(conversationId: String) {
    viewModelScope.launch(Dispatchers.Main) {
        if (dotIsolatedRegistry.contains(conversationId)) return@launch
        val focused = store.currentConversation.value
        if (focused?.id != conversationId && conversations.value.none { it.id == conversationId }) return@launch
        val target = backendRegistry.findConversation(conversationId, focused) ?: return@launch
        if (dotIsolatedRegistry.isIsolated(target)) return@launch
        cancelPendingAcpFirstSend(conversationId = target.id)
        backendRegistry.stopStreaming(target)
    }
}

internal fun ChatViewModel.respondApprovalFromNotificationImpl(conversationId: String, approve: Boolean) {
    viewModelScope.launch(Dispatchers.Main) {
        // 0. Rust-managed ACP / Paseo pending approvals first
        val rustAcpPending = rustAcpBackend.pendingApprovals.value.firstOrNull {
            rustAcpBackend.ownsPendingApproval(conversationId, it)
        }
        if (rustAcpPending != null) {
            rustAcpBackend.answerApproval(conversationId, rustAcpPending.requestId, if (approve) "allow_once" else "reject_once")
            return@launch
        }
        val rustPaseoPending = rustPaseoBackend.pendingApprovals.value.firstOrNull {
            rustPaseoBackend.ownsPendingApproval(conversationId, it)
        }
        if (rustPaseoPending != null) {
            rustPaseoBackend.answerApproval(conversationId, rustPaseoPending.requestId, if (approve) "allow" else "deny")
            return@launch
        }

        // 1. Paseo pending permission (legacy fallback)
        val paseoPermission = paseoBackend.permissions.value.values.firstOrNull { it.agentId == conversationId && !it.isQuestion }
        if (paseoPermission != null) {
            val action = if (approve) {
                paseoPermission.actions.firstOrNull { it.behavior == "allow" }
                    ?: ai.antigem.data.agent.paseo.PaseoPermissionAction(null, "允许", "allow")
            } else {
                paseoPermission.actions.firstOrNull { it.behavior == "deny" }
                    ?: ai.antigem.data.agent.paseo.PaseoPermissionAction(null, "拒绝", "deny")
            }
            paseoBackend.answerPermission(paseoPermission, action)
            return@launch
        }

        // 2. ACP pending approval
        val acpApproval = acpBackend.controls(conversationId)?.approval
        if (acpApproval != null) {
            val choiceId = if (approve) {
                acpApproval.choices.firstOrNull { it.approvalKind == "allow_once" }?.id
                    ?: acpApproval.choices.firstOrNull { it.id != acpApproval.denyId }?.id
            } else {
                acpApproval.denyId
                    ?: acpApproval.choices.firstOrNull { it.approvalKind == "reject_once" }?.id
            }
            acpBackend.answerApproval(conversationId, acpApproval.id, choiceId)
            return@launch
        }

        // 3. Native Agent pending tool approval (AGY / Codex / Claude / DSH / OpenCode)
        val current = store.currentConversation.value
        if (current?.id == conversationId) {
            val pendingMsg = messages.value.lastOrNull { msg ->
                msg.role == MessageRole.ASSISTANT && msg.toolCalls.any { it.status == "PENDING_APPROVAL" }
            }
            val pendingTool = pendingMsg?.toolCalls?.lastOrNull { it.status == "PENDING_APPROVAL" }
            if (pendingMsg != null && pendingTool != null) {
                if (approve) approveAndExecuteTerminalTool(pendingTool, pendingMsg.id)
                else rejectTerminalTool(pendingTool, pendingMsg.id)
            }
        }
    }
}
