package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentControlTextTest {
    @Test fun sameNativeIdCanHaveDifferentPermissionSemantics() {
        val codex = AgentControlChoice("auto", "Default Permissions")
        val claude = AgentControlChoice("auto", "Auto mode")
        val control = AgentControl("mode", "Permission", "auto", listOf(codex), category = "permission")
        assertEquals(R.string.quick_permission_default, AgentControlText.choiceRes(control, codex))
        assertEquals(R.string.quick_permission_smart, AgentControlText.choiceRes(control, claude))
        assertNull(AgentControlText.choiceRes(control, AgentControlChoice("auto", "auto")))
    }

    @Test fun knownReasoningLabelsUseSharedTranslations() {
        val choice = AgentControlChoice("xhigh", "XHigh")
        val control = AgentControl("reasoning", "Reasoning", "xhigh", listOf(choice), category = "reasoning")
        assertEquals(R.string.claude_ui_kit_effort_xhigh, AgentControlText.choiceRes(control, choice))
        assertNull(AgentControlText.choiceRes(control, AgentControlChoice("custom", "Vendor-specific tier")))
        val variant = control.copy(category = "model_config")
        assertNull(AgentControlText.choiceRes(variant, choice))
        assertEquals("xhigh", choice.id)
    }

    @Test fun nativeTitlesAndKnownLevelsFollowTheSelectedLanguage() {
        val control = AgentControl("reasoning", "推理", "ultra", emptyList(), category = "thought_level")
        val choice = AgentControlChoice("ultra", "Ultra")
        assertEquals(R.string.composer_effort_ultra, AgentControlText.choiceRes(control, choice))
        assertNull(AgentControlText.choiceRes(control.copy(category = "model_config"), choice))
        assertEquals(R.string.composer_permission_custom, AgentControlText.titleRes("权限 · 自定义"))
        assertEquals(R.string.composer_permission_syncing, AgentControlText.titleRes("权限 · 待同步"))
    }

    @Test fun commonAcpPermissionLabelsAndTitlesLocalizeCleanly() {
        val control = AgentControl("approval_policy", "Approval Policy", "on-request", emptyList(), category = "permission")
        assertEquals(R.string.agent_control_approval_policy, AgentControlText.titleRes(control.label))
        assertEquals(R.string.codex_preset_request, AgentControlText.choiceRes(control, AgentControlChoice("on-request", "on-request")))
        assertEquals(R.string.quick_permission_edit, AgentControlText.choiceRes(control, AgentControlChoice("auto_edit", "Auto Edit")))
        assertEquals(R.string.quick_permission_auto, AgentControlText.choiceRes(control, AgentControlChoice("yolo", "YOLO")))
        assertEquals(R.string.quick_permission_full_authority, AgentControlText.choiceRes(control, AgentControlChoice("danger-full-access", "danger-full-access")))
        assertEquals(R.string.agent_control_desc_agy_default, AgentControlText.descriptionRes("Ask before edits and commands, per your permission settings"))
    }
    @Test fun nativeProfilePolicySandboxAndSpeedUseSharedLabels() {
        val profile = AgentControl("permissionProfile", "Permission Profile", ":workspace", emptyList(), category = "permission")
        assertEquals(R.string.agent_control_permissions, AgentControlText.titleRes(profile.label))
        assertEquals(R.string.codex_preset_workspace, AgentControlText.choiceRes(profile, AgentControlChoice(":workspace", ":workspace")))
        assertNull(AgentControlText.choiceRes(profile, AgentControlChoice(":my-custom", "Custom Policy")))
        val policy = profile.copy(id = "approvalPolicy")
        assertEquals(R.string.codex_preset_failure, AgentControlText.choiceRes(policy, AgentControlChoice("on-failure", "on-failure")))
        assertEquals(R.string.codex_preset_risk, AgentControlText.choiceRes(policy, AgentControlChoice("unless-trusted", "unless-trusted")))
        val sandbox = profile.copy(id = "sandboxMode")
        assertEquals(R.string.codex_preset_limited, AgentControlText.choiceRes(sandbox, AgentControlChoice("workspace-write", "workspace-write")))
        val speed = profile.copy(id = "serviceTier", category = "speed")
        assertEquals(R.string.agent_control_flex, AgentControlText.choiceRes(speed, AgentControlChoice("flex", "Flex")))
        assertEquals(R.string.agent_control_fast, AgentControlText.choiceRes(speed, AgentControlChoice("priority", "Priority")))
        assertEquals(R.string.agent_control_ultrafast, AgentControlText.choiceRes(speed, AgentControlChoice("ultrafast", "Ultra-fast")))
        assertNull(AgentControlText.choiceRes(speed, AgentControlChoice("future", "Vendor-specific")))
        assertEquals(R.string.agent_control_reasoning_summary, AgentControlText.titleRes("Reasoning Summary"))
        assertEquals(R.string.agent_control_summary_concise, AgentControlText.choiceRes(profile.copy(id = "reasoningSummary", category = "thought_level"), AgentControlChoice("concise", "concise")))
        assertEquals(R.string.agent_control_reviewer_agent, AgentControlText.choiceRes(profile.copy(id = "approvalsReviewer", category = "review"), AgentControlChoice("guardian_subagent", "guardian_subagent")))
    }
    @Test fun dshPresetLabelsFollowOfficialLocaleWithoutRenamingCustomModes() {
        val control = AgentControl("agentPreset", "Agent preset", "ptc", emptyList(), category = "agent_preset")
        assertEquals(R.string.agent_control_preset, AgentControlText.titleRes(control.label))
        assertEquals(R.string.dsh_preset_standard, AgentControlText.choiceRes(control, AgentControlChoice("standard", "standard")))
        assertEquals(R.string.dsh_preset_chat, AgentControlText.choiceRes(control, AgentControlChoice("chat", "chat")))
        assertEquals(R.string.dsh_preset_agent, AgentControlText.choiceRes(control, AgentControlChoice("ptc", "ptc")))
        assertEquals(R.string.dsh_preset_minimal, AgentControlText.choiceRes(control, AgentControlChoice("minimal", "minimal")))
        assertNull(AgentControlText.choiceRes(control, AgentControlChoice("ptc", "My custom mode")))
        assertNull(AgentControlText.choiceRes(control, AgentControlChoice("custom", "custom")))
    }
}
