package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.remote.dto.PermissionScopes
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.PendingToolApproval
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.ui.designsystem.DsRoundedIcons

/**
 * Antigravity's pending tool approvals as approval-panel items: allow once, always allow (conversation /
 * workspace / everywhere), or deny with a reason.
 */
fun agyApprovalItems(
    context: android.content.Context,
    pending: List<PendingToolApproval>,
    onApprove: (toolCall: ToolCall, messageId: String, scope: String) -> Unit,
    onReject: (toolCall: ToolCall, messageId: String, reason: String?) -> Unit
): List<ApprovalItem> = pending.map { approval ->
    val call = approval.toolCall
    val (icon, title) = when (call.toolType) {
        ToolType.BASH -> DsRoundedIcons.Terminal to context.getString(R.string.main_ui_run_a_command)
        ToolType.EDIT_FILE -> DsRoundedIcons.Edit to context.getString(R.string.main_ui_edit_a_file)
        ToolType.VIEW_FILE, ToolType.LIST_DIR, ToolType.FIND, ToolType.GREP_SEARCH -> DsRoundedIcons.FolderOpen to context.getString(R.string.main_ui_read_files)
        ToolType.SEARCH_WEB -> DsRoundedIcons.Search to context.getString(R.string.main_ui_search_the_web)
        ToolType.READ_URL -> DsRoundedIcons.Globe to context.getString(R.string.main_ui_open_a_web_page)
        ToolType.GENERATE_IMAGE -> DsRoundedIcons.Image to context.getString(R.string.main_ui_generate_an_image)
        ToolType.MCP -> DsRoundedIcons.Extensions to context.getString(R.string.main_ui_use, call.name.substringAfterLast("__"))
        else -> DsRoundedIcons.Security to context.getString(R.string.main_ui_allow, call.name)
    }
    val body = call.command.ifBlank { call.output }.trim()
    val preview = body.takeIf { it.isNotEmpty() }?.let {
        if (call.toolType == ToolType.BASH) "$ $it" else it
    }
    val subtitle = call.name.trim().takeIf {
        it.isNotEmpty() && !it.equals(title.trim(), ignoreCase = true) && !title.trim().endsWith(it, ignoreCase = true)
    }
    val target = call.filePaths
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString(" · ")
        .takeIf { it.isNotBlank() }
    // Only PermissionInteraction carries a native PermissionScope. MCP,
    // browser and artifact interactions carry a single confirmation boolean.
    val supportsScope = call.interactionType.equals("permission", ignoreCase = true)
    fun scopeAllowed(value: String): Boolean = call.nativeApprovalScopes?.let { scopes ->
        value in scopes || (value == PermissionScopes.PROJECT && PermissionScopes.WORKSPACE in scopes)
    } ?: true
    fun scope(label: String, description: String, value: String) =
        ApprovalChoice(label, description) {
            val native = if (value == PermissionScopes.PROJECT && call.nativeApprovalScopes?.let {
                    value !in it && PermissionScopes.WORKSPACE in it
                } == true) PermissionScopes.WORKSPACE else value
            onApprove(call, approval.messageId, native)
        }
    ApprovalItem(
        key = call.id,
        agent = AgentKind.AGY,
        icon = icon,
        title = title,
        subtitle = subtitle,
        target = target,
        preview = preview,
        primary = ApprovalChoice(context.getString(R.string.app_permissions_dialog_allow)) { onApprove(call, approval.messageId, PermissionScopes.ONCE) },
        always = if (supportsScope) listOfNotNull(
            scope(context.getString(R.string.main_ui_for_this_conversation), context.getString(R.string.main_ui_don_t_ask_again_in_this_chat), PermissionScopes.CONVERSATION).takeIf { scopeAllowed(PermissionScopes.CONVERSATION) },
            scope(context.getString(R.string.main_ui_in_this_workspace), context.getString(R.string.main_ui_don_t_ask_again_in_this_project), PermissionScopes.PROJECT).takeIf { scopeAllowed(PermissionScopes.PROJECT) },
            scope(context.getString(R.string.main_ui_everywhere), context.getString(R.string.main_ui_don_t_ask_again_anywhere), PermissionScopes.GLOBAL).takeIf { scopeAllowed(PermissionScopes.GLOBAL) }
        ) else emptyList(),
        denyPlaceholder = context.getString(R.string.main_ui_tell_antigravity_what_to_do_instead_optional),
        onDeny = { onReject(call, approval.messageId, it) }
    )
}
