package com.agclio.ui.components

import android.content.Context
import com.agclio.core.resources.R
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlChoice
import java.util.Locale

/** Shared display-only localization for native chat controls and settings.
 * Match known semantics and advertised labels, never rewrite native operation IDs.
 * Unknown labels and descriptions remain visible exactly as the provider returned them. */
object AgentControlText {
    fun permissionLabel(context: Context, kind: String): String? =
        permissionRes(kind)?.let { context.getString(it) }

    fun localize(context: Context, control: AgentControl): AgentControl = control.copy(
        label = if (control.type == com.agclio.data.agent.AgentControlType.TOGGLE &&
            control.semantic == AgentControlCategory.REASONING && control.label.equals("Thinking", ignoreCase = true)
        ) context.getString(R.string.agent_control_thinking_toggle)
        else titleRes(control.label)?.let { context.getString(it) } ?: control.label,
        description = description(context, control.description),
        choices = control.choices.map { choice ->
            choice.copy(
                label = choiceRes(control, choice)?.let { context.getString(it) } ?: choice.label,
                description = description(context, choice.description)
            )
        }
    )

    private fun normalized(value: String): String = value.trim().lowercase(Locale.ROOT)

    internal fun permissionRes(kind: String): Int? = when (kind) {
        "read_only" -> R.string.quick_permission_read_only
        "manual" -> R.string.quick_permission_manual
        "auto" -> R.string.quick_permission_auto
        "edit" -> R.string.quick_permission_edit
        "smart" -> R.string.quick_permission_smart
        "full_access" -> R.string.quick_permission_full_access
        "full_authority" -> R.string.quick_permission_full_authority
        "default" -> R.string.quick_permission_default
        "inherit" -> R.string.quick_permission_inherit
        "plan" -> R.string.quick_permission_plan
        "build" -> R.string.quick_permission_build
        else -> null
    }

    // The native fields are shared by settings and chat; match only the known enum values.
    fun permissionProfileRes(value: String): Int? = when (normalized(value).trimStart(':')) {
        "read-only", "readonly" -> R.string.codex_preset_read
        "workspace", "workspace-write", "auto", "default" -> R.string.codex_preset_workspace
        "danger-full-access", "full-access", "full", "unrestricted" -> R.string.codex_preset_full
        "ask", "on-request", "untrusted" -> R.string.codex_preset_ask
        else -> null
    }

    fun approvalPolicyRes(value: String): Int? = when (normalized(value)) {
        "untrusted", "unless-trusted" -> R.string.codex_preset_risk
        "on-request", "onrequest" -> R.string.codex_preset_request
        "on-failure", "onfailure" -> R.string.codex_preset_failure
        "never" -> R.string.codex_preset_never
        else -> null
    }

    fun sandboxTypeRes(value: String): Int? = when (normalized(value)) {
        "read-only", "readonly" -> R.string.codex_preset_readonly
        "workspace-write", "workspacewrite" -> R.string.codex_preset_limited
        "danger-full-access", "dangerfullaccess", "full-access", "fullaccess" -> R.string.codex_preset_unlimited
        else -> null
    }

    internal fun titleRes(label: String): Int? = when (normalized(label)) {
        "agent preset", "智能体预设", "预设" -> R.string.agent_control_preset
        "权限 · 自定义" -> R.string.composer_permission_custom
        "权限 · 待同步" -> R.string.composer_permission_syncing
        "权限", "permission", "permissions", "permission mode", "permission policy", "permission profile",
        "auto execution policy" -> R.string.agent_control_permissions
        "模式", "mode", "execution mode", "agent mode", "session mode", "collaboration mode",
        "planning mode" -> R.string.agent_control_mode
        "推理", "reasoning", "reasoning effort", "thinking level", "thinking", "effort" -> R.string.agent_control_reasoning
        "模型变体", "model variant", "variant" -> R.string.agent_control_variant
        "速度", "speed", "service tier" -> R.string.agent_control_speed
        "fast", "fast mode" -> R.string.agent_control_fast
        "auto accept" -> R.string.agent_control_auto_accept
        "plan", "plan mode" -> R.string.quick_permission_plan
        "approval", "tool approval", "approval policy" -> R.string.agent_control_approval_policy
        "sandbox", "sandbox mode" -> R.string.agent_control_sandbox
        "network access" -> R.string.agent_control_network
        "web search" -> R.string.agent_control_web_search
        "approvals reviewer", "approval reviewer" -> R.string.agent_control_approval_reviewer
        "verbosity" -> R.string.agent_control_verbosity
        "reasoning summary" -> R.string.agent_control_reasoning_summary
        else -> null
    }

    fun choiceRes(control: AgentControl, choice: AgentControlChoice): Int? {
        choice.permissionKind?.let { permissionRes(it) }?.let { return it }
        val label = normalized(choice.label)
        val choiceId = normalized(choice.id)
        if (label == choiceId) {
            val field = normalized(control.id).replace("_", "").replace("-", "")
            val resource = when (field) {
                "agentpreset" -> when (choiceId) {
                    "standard" -> R.string.dsh_preset_standard
                    "chat" -> R.string.dsh_preset_chat
                    "ptc" -> R.string.dsh_preset_agent
                    "minimal" -> R.string.dsh_preset_minimal
                    "cordis" -> R.string.dsh_preset_creator
                    else -> null
                }
                "approvalsreviewer" -> when (choiceId) {
                    "user" -> R.string.agent_control_reviewer_user
                    "guardian_subagent" -> R.string.agent_control_reviewer_agent
                    else -> null
                }
                "verbosity" -> when (choiceId) {
                    "low" -> R.string.claude_ui_kit_effort_low
                    "medium" -> R.string.claude_ui_kit_effort_medium
                    "high" -> R.string.claude_ui_kit_effort_high
                    else -> null
                }
                "reasoningsummary" -> when (choiceId) {
                    "auto" -> R.string.quick_permission_auto
                    "concise" -> R.string.agent_control_summary_concise
                    "detailed" -> R.string.agent_control_summary_detailed
                    "none" -> R.string.agclio_ui_off
                    else -> null
                }
                else -> null
            }
            if (resource != null) return resource
        }
        if (control.semantic == AgentControlCategory.REASONING) return when (label) {
            "默认", "default" -> R.string.claude_ui_kit_effort_default
            "on", "on (default)", "true" -> R.string.agclio_composer_on
            "none", "off", "off (default)", "false" -> R.string.agclio_ui_off
            "minimal" -> R.string.agent_control_minimal
            "low" -> R.string.claude_ui_kit_effort_low
            "medium", "med" -> R.string.claude_ui_kit_effort_medium
            "high" -> R.string.claude_ui_kit_effort_high
            "xhigh", "x-high", "extra high", "very high" -> R.string.claude_ui_kit_effort_xhigh
            "max", "maximum" -> R.string.claude_ui_kit_effort_max
            "ultra" -> R.string.composer_effort_ultra
            "persistent" -> R.string.agclio_attachment_menu_codex_persistent
            "standard" -> R.string.agent_control_standard
            "extended" -> R.string.quick_permission_extended
            else -> null
        }
        if (control.semantic == AgentControlCategory.PERMISSION && label == choiceId) {
            val field = normalized(control.id).replace("_", "").replace("-", "")
            val nativeResource = when (field) {
                "permissionprofile" -> permissionProfileRes(choice.id)
                "approvalpolicy" -> approvalPolicyRes(choice.id)
                "sandboxmode" -> sandboxTypeRes(choice.id)
                else -> null
            }
            if (nativeResource != null) return nativeResource
        }
        if (control.semantic in setOf(AgentControlCategory.MODE, AgentControlCategory.PERMISSION)) {
            if (control.id.equals("planningMode", ignoreCase = true)) {
                return when (choiceId) {
                    "true" -> R.string.quick_permission_plan
                    "false" -> R.string.codex_control_execute
                    else -> null
                }
            }
            when (choiceId) {
                "cascade_commands_auto_execution_off" -> return R.string.quick_permission_manual
                "cascade_commands_auto_execution_auto" -> return R.string.quick_permission_smart
                "cascade_commands_auto_execution_eager" -> return R.string.quick_permission_complete
                "cascade_commands_auto_execution_proceed_in_sandbox" -> return R.string.agent_control_sandbox
            }
            // The advertised label (not the ambiguous ID) distinguishes these policies.
            return when (label) {
                "默认", "default", "default permissions", "default mode" -> R.string.quick_permission_default
                "always ask", "manual", "request review", "ask", "ask always",
                "ask before edits", "ask before running", "ask on request",
                "on-request", "on request", "untrusted", "suggest" -> R.string.quick_permission_manual
                "auto-review", "auto review", "auto mode" -> R.string.quick_permission_smart
                "accept file edits", "accept edits", "auto-edit", "auto edit",
                "auto-edits", "auto edits", "edit automatically",
                "workspace-write", "workspace write" -> R.string.quick_permission_edit
                "full-auto", "full auto", "auto-approve", "auto approve",
                "yolo", "yolo mode", "allow all", "never" -> R.string.quick_permission_auto
                "bypass", "bypass permissions", "danger-full-access", "danger full access",
                "full authority", "unrestricted", "don't ask", "dontask", "skip permissions" -> R.string.quick_permission_full_authority
                "full access", "full-access" -> R.string.quick_permission_complete
                "plan", "plan mode" -> R.string.quick_permission_plan
                "execute" -> R.string.codex_control_execute.takeIf { control.semantic == AgentControlCategory.MODE }
                "build" -> if (control.semantic == AgentControlCategory.MODE) R.string.codex_control_execute
                    else R.string.quick_permission_build
                "code", "agent", "act" -> R.string.quick_permission_build
                "read only", "read-only", "readonly", "ask only", "architect" -> R.string.quick_permission_read_only
                "inherit", "use global settings" -> R.string.quick_permission_inherit
                else -> null
            }
        }
        if (control.semantic == AgentControlCategory.MODEL_CONFIG && (label == "default" || label == "默认")) {
            return R.string.quick_permission_default
        }
        if (control.semantic == AgentControlCategory.SPEED || control.id.removePrefix("feature:") == "service_tier") {
            return when (label) {
                "normal", "standard", "default" -> R.string.agent_control_standard
                "fast", "priority" -> R.string.agent_control_fast
                "flex" -> R.string.agent_control_flex
                "ultrafast", "ultra-fast", "ultra fast" -> R.string.agent_control_ultrafast
                else -> null
            }
        }
        return when {
            choice.id == "true" && label in setOf("true", "on", "enabled") -> R.string.agclio_composer_on
            choice.id == "false" && label in setOf("false", "off", "disabled") -> R.string.agclio_ui_off
            else -> null
        }
    }

    private fun description(context: Context, value: String): String =
        descriptionRes(value.trim())?.let { context.getString(it) } ?: value

    internal fun descriptionRes(value: String): Int? = when (value.trim().trimEnd('.').lowercase(Locale.ROOT)) {
        "edit files and run commands with codex's default approval flow" -> R.string.agent_control_desc_codex_default
        "same workspace-write permissions as default, but eligible `on-request` approvals are routed through the auto-reviewer subagent" -> R.string.agent_control_desc_codex_review
        "edit files, run commands, and access the network without additional prompts" -> R.string.agent_control_desc_codex_full
        "analyze the codebase without executing tools or edits" -> R.string.agent_control_desc_claude_plan
        "prompts for permission the first time a tool is used" -> R.string.agent_control_desc_claude_ask
        "automatically approves edit-focused tools without prompting" -> R.string.agent_control_desc_claude_edit
        "uses a model classifier to review permission prompts automatically" -> R.string.agent_control_desc_claude_auto
        "skip all permission prompts (use with caution)" -> R.string.agent_control_desc_claude_bypass
        "allows edits and tool execution for implementation work" -> R.string.agent_control_desc_build
        "read-only planning mode that avoids file edits" -> R.string.agent_control_desc_plan
        "automatically approves opencode tool permission prompts", "auto accept permission prompts" -> R.string.agent_control_desc_auto_accept
        "choose processing speed. faster tiers increase usage" -> R.string.agent_control_desc_speed
        "switch codex into planning-only collaboration mode" -> R.string.agent_control_desc_codex_plan
        "lower latency responses at higher token cost" -> R.string.agent_control_desc_fast
        "let claude plan workflows for substantive tasks" -> R.string.agent_control_desc_ultracode
        "slower processing, reduced usage" -> R.string.agent_control_desc_flex
        "ask before edits and commands, per your permission settings" -> R.string.agent_control_desc_agy_default
        else -> null
    }
}
