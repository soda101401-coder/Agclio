package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControlChoice

/** Localize standard permission chrome without changing, or interpreting, provider-owned wording. */
internal fun executionApprovalTitleRes(title: String, requestKind: String?): Int? =
    if (title.isBlank() || title == requestKind || title in setOf("Approval", "Permission", "DSH Permission")) {
        R.string.agclio_chat_approval_permission_request
    } else null

internal fun executionApprovalChoiceLabelRes(choice: AgentControlChoice): Int? {
    // Canonical ACP option kinds or the exact generic fallback synthesized by the bridge.
    // Native scope/target labels and other provider-defined choices must retain their wording.
    val label = choice.label.trim()
    val labelIsId = label.isEmpty() || label == choice.id
    return when (choice.approvalKind) {
        "allow_once" -> if (labelIsId || label in setOf("Allow", "Allow once", "Allow Once")) {
            R.string.agclio_chat_approval_allow_once
        } else null
        "allow_always" -> if (labelIsId || label in setOf("Always allow", "Always Allow", "Allow always", "Allow Always")) {
            R.string.agclio_chat_approval_always_allow
        } else null
        "reject_once" -> if (labelIsId || label in setOf("Deny", "Reject", "Decline")) {
            R.string.agclio_chat_approval_decline
        } else null
        "reject_always" -> if (labelIsId || label in setOf("Always deny", "Always Deny", "Always reject", "Always Reject")) {
            R.string.agclio_chat_approval_always_decline
        } else null
        null -> when {
            choice.id == "allow" && label == "Allow" -> R.string.agclio_chat_approval_allow
            choice.id == "deny" && label == "Deny" -> R.string.agclio_chat_approval_decline
            else -> null
        }
        else -> null
    }
}
