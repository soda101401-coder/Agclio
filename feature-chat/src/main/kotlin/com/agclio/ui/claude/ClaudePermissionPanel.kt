package com.agclio.ui.claude

import com.agclio.core.resources.R
import com.agclio.data.agent.claude.ClaudeTranscript
import com.agclio.domain.model.AgentKind
import com.agclio.ui.agents.ApprovalChoice
import com.agclio.ui.agents.ApprovalItem
import com.agclio.ui.designsystem.DsRoundedIcons
import android.content.Context
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Claude's permission prompts as approval-panel items: tool approvals (allow once / always allow from Claude's
 * suggestions / deny with feedback) and plan approval (ExitPlanMode). Questions (AskUserQuestion) go to the
 * question panel instead.
 */
fun claudeApprovalItems(
    context: Context,
    pending: List<ClaudeTranscript.PendingPermission>,
    onApprovePlan: (ClaudeTranscript.PendingPermission, String) -> Unit,
    onKeepPlanning: (ClaudeTranscript.PendingPermission, String) -> Unit,
    onApproveTool: (ClaudeTranscript.PendingPermission, Int) -> Unit,
    onRejectTool: (ClaudeTranscript.PendingPermission, String?) -> Unit,
): List<ApprovalItem> =
    pending.filterNot { it.toolName == "AskUserQuestion" }.map { p ->
        if (p.toolName == "ExitPlanMode") {
            ApprovalItem(
                key = p.toolUseId,
                agent = AgentKind.CLAUDE,
                icon = DsRoundedIcons.Plan,
                title = context.getString(R.string.claude_permission_panel_review_plan),
                subtitle = context.getString(R.string.claude_permission_panel_plan_mode),
                markdown = (p.input["plan"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { context.getString(R.string.claude_permission_panel_empty_plan) },
                primary = ApprovalChoice(context.getString(R.string.claude_permission_panel_approve_auto_accept)) { onApprovePlan(p, "acceptEdits") },
                secondary = listOf(ApprovalChoice(context.getString(R.string.claude_permission_panel_approve_review_each)) { onApprovePlan(p, "default") }),
                denyLabel = context.getString(R.string.claude_permission_panel_keep_planning),
                denyPlaceholder = context.getString(R.string.claude_permission_panel_plan_change_hint),
                onDeny = { onKeepPlanning(p, it.orEmpty()) }
            )
        } else {
            val (icon, title) = toolTitle(context, p.toolName)
            val sessionSuggestion = p.suggestions.orEmpty().withIndex().singleOrNull {
                (it.value as? JsonObject)?.let { suggestion -> str(suggestion, "destination") == "session" } == true
            }
            ApprovalItem(
                key = p.toolUseId,
                agent = AgentKind.CLAUDE,
                icon = icon,
                title = title,
                subtitle = if (p.toolName.startsWith("mcp__")) "MCP · " + p.toolName.removePrefix("mcp__").substringBefore("__") else p.toolName,
                target = toolTarget(p.toolName, p.input, p.blockedPath),
                preview = toolPreview(context, p.toolName, p.input),
                reason = p.reason,
                primary = ApprovalChoice(context.getString(R.string.claude_permission_panel_allow)) { onApproveTool(p, -1) },
                directDecision = true,
                cancelFeedback = true,
                sessionChoice = sessionSuggestion?.let { (index, raw) ->
                    ApprovalChoice(context.getString(R.string.agclio_chat_permission_session),
                        describeSuggestion(context, raw as JsonObject)) { onApproveTool(p, index) }
                },
                always = p.suggestions.orEmpty().mapIndexedNotNull { i, s ->
                    if (i == sessionSuggestion?.index) null
                    else (s as? JsonObject)?.let { ApprovalChoice(describeSuggestion(context, it)) { onApproveTool(p, i) } }
                },
                denyPlaceholder = context.getString(R.string.claude_permission_panel_deny_placeholder),
                onDeny = { onRejectTool(p, it) }
            )
        }
    }

private fun toolTitle(context: Context, name: String): Pair<ImageVector, String> = when {
    name == "Bash" -> DsRoundedIcons.Terminal to context.getString(R.string.claude_permission_panel_run_command)
    name == "Write" -> DsRoundedIcons.Add to context.getString(R.string.claude_permission_panel_create_file)
    name == "Edit" || name == "MultiEdit" -> DsRoundedIcons.Edit to context.getString(R.string.claude_permission_panel_edit_file)
    name == "NotebookEdit" -> DsRoundedIcons.Edit to context.getString(R.string.claude_permission_panel_edit_notebook)
    name == "WebFetch" -> DsRoundedIcons.Globe to context.getString(R.string.claude_permission_panel_fetch_web_page)
    name == "WebSearch" -> DsRoundedIcons.Search to context.getString(R.string.claude_permission_panel_search_web)
    name == "Read" || name == "Glob" || name == "Grep" || name == "LS" -> DsRoundedIcons.FolderOpen to context.getString(R.string.claude_permission_panel_read_outside_project)
    name.startsWith("mcp__") -> DsRoundedIcons.Extensions to context.getString(R.string.claude_permission_panel_use_tool, name.substringAfterLast("__"))
    else -> DsRoundedIcons.Security to context.getString(R.string.claude_permission_panel_allow_tool, name)
}

private fun toolTarget(name: String, input: JsonObject, blockedPath: String?): String? = when (name) {
    "Write", "Edit", "MultiEdit", "NotebookEdit" -> str(input, "file_path").ifBlank { str(input, "notebook_path") }.ifBlank { null }
    "WebFetch" -> str(input, "url").ifBlank { null }
    else -> blockedPath
}

private fun str(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun toolPreview(context: Context, name: String, input: JsonObject): String = when (name) {
    "Bash" -> "$ " + str(input, "command") + str(input, "description").takeIf { it.isNotBlank() }?.let { "\n# $it" }.orEmpty()
    "Write" -> str(input, "content").lines().take(40).joinToString("\n") { "+ $it" }
    "Edit" -> str(input, "old_string").lines().take(20).joinToString("\n") { "- $it" } + "\n" +
        str(input, "new_string").lines().take(20).joinToString("\n") { "+ $it" }
    "MultiEdit" -> context.getString(R.string.claude_permission_panel_multi_edit_count, (input["edits"] as? JsonArray)?.size ?: 0)
    "WebFetch" -> str(input, "prompt")
    "WebSearch" -> str(input, "query")
    else -> input.entries.joinToString("\n") { (k, v) -> "$k: ${shortValue(v)}" }
}

private fun shortValue(v: JsonElement): String = when (v) {
    is JsonPrimitive -> v.contentOrNull.orEmpty().take(200)
    else -> v.toString().take(200)
}

/** Text for one `permission_suggestions` entry. */
private fun describeSuggestion(context: Context, s: JsonObject): String {
    val where = when (str(s, "destination")) {
        "session" -> context.getString(R.string.claude_permission_panel_scope_session)
        "localSettings" -> context.getString(R.string.claude_permission_panel_scope_local)
        "projectSettings" -> context.getString(R.string.claude_permission_panel_scope_project)
        "userSettings" -> context.getString(R.string.claude_permission_panel_scope_user)
        else -> ""
    }
    return when (str(s, "type")) {
        "addRules", "replaceRules" -> {
            val rules = (s["rules"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.joinToString(", ") { r ->
                val content = str(r, "ruleContent")
                if (content.isBlank()) str(r, "toolName") else "${str(r, "toolName")}($content)"
            }
            context.getString(R.string.claude_permission_panel_always_allow, rules, where).trim()
        }
        "addDirectories" -> {
            val dirs = (s["directories"] as? JsonArray).orEmpty().joinToString(", ") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
            context.getString(R.string.claude_permission_panel_allow_access, dirs, where).trim()
        }
        "setMode" -> context.getString(R.string.claude_permission_panel_switch_to, permissionModeLabel(context, str(s, "mode")), where).trim()
        else -> str(s, "type")
    }
}
