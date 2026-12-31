package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentControlChoice

/** Localize standard permission chrome without changing, or interpreting, provider-owned wording. */
internal fun executionApprovalTitleRes(title: String, requestKind: String?): Int? =
    when {
        title == "Run command" && (requestKind == null || requestKind in setOf("item/commandExecution/requestApproval", "execCommandApproval")) ->
            R.string.codex_chat_ui_run_command
        title == "Apply file changes" && (requestKind == null || requestKind in setOf("item/fileChange/requestApproval", "applyPatchApproval")) ->
            R.string.codex_chat_ui_change_files
        title == "Grant permissions" && (requestKind == null || requestKind == "item/permissions/requestApproval") ->
            R.string.codex_chat_ui_grant_more_access
        title.isBlank() || title == requestKind || title in setOf("Approval", "Permission", "DSH Permission") ->
            R.string.agclio_chat_approval_permission_request
        else -> null
    }

internal fun executionApprovalChoiceLabelRes(choice: AgentControlChoice): Int? {
    // Canonical ACP option kinds or the exact generic fallback synthesized by the bridge.
    // Native scope/target labels and other provider-defined choices must retain their wording.
    val label = choice.label.trim()
    val labelIsId = label.isEmpty() || label == choice.id
    if (choice.id == "acceptForSession" && choice.approvalKind == "allow_always" && (labelIsId || label == "Allow for session"))
        return R.string.codex_chat_ui_allow_for_session
    if (choice.id == "cancel" && choice.approvalKind == "reject_always" && (labelIsId || label == "Cancel turn"))
        return R.string.agclio_chat_codex_approval_decline_stop
    return when (choice.approvalKind) {
        "allow_once" -> if (labelIsId || label in setOf("Allow", "Allow once", "Allow Once", "Accept")) {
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

/** Only explicit ordinary native allow/reject pairs use confirm/cancel chrome.
 * Multiple allow choices (plan review), arbitrary options, or stop-only requests
 * retain their own wording and ordering. Session must be explicitly named, not
 * inferred from the broad ACP allow_always category.
 */
internal data class StandardPermissionChoices(
    val allow: AgentControlChoice,
    val deny: AgentControlChoice,
    val session: AgentControlChoice?,
)

internal fun standardPermissionChoices(
    choices: List<AgentControlChoice>,
    requestKind: String?,
): StandardPermissionChoices? {
    fun standardLabel(choice: AgentControlChoice): Boolean =
        executionApprovalChoiceLabelRes(choice) != null ||
            (choice.id == "scope:PERMISSION_SCOPE_ONCE" && choice.label == "once")
    val allow = choices.singleOrNull {
        (it.approvalKind == "allow_once" || it.approvalKind == null && it.id == "allow") && standardLabel(it)
    } ?: return null
    // Special plan branches may also be allow_once but are not interchangeable.
    if (choices.count { it.approvalKind == "allow_once" || it.approvalKind == null && it.id == "allow" } != 1) return null
    val deny = choices.singleOrNull {
        (it.approvalKind == "reject_once" || it.approvalKind == null && it.id == "deny") &&
            (standardLabel(it) || it.id == "decline" && it.label == "Decline and continue")
    } ?: return null
    val session = choices.singleOrNull {
        it.approvalKind == "allow_always" &&
            ((requestKind in setOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval",
                "execCommandApproval", "applyPatchApproval") && it.id == "acceptForSession") ||
                (requestKind == "permission" && it.id == "scope:PERMISSION_SCOPE_CONVERSATION"))
    }
    return StandardPermissionChoices(allow, deny, session)
}
