package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentControlChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExecutionApprovalLabelsTest {
    @Test fun nativeStandardTitlesAndDecisionsLocalizeWithoutChangingIds() {
        assertEquals(R.string.codex_chat_ui_run_command, executionApprovalTitleRes("Run command", "item/commandExecution/requestApproval"))
        assertEquals(R.string.codex_chat_ui_change_files, executionApprovalTitleRes("Apply file changes", "item/fileChange/requestApproval"))
        assertEquals(R.string.codex_chat_ui_grant_more_access, executionApprovalTitleRes("Grant permissions", "item/permissions/requestApproval"))
        assertNull(executionApprovalTitleRes("Read custom tool settings", "custom"))
        val allow = AgentControlChoice("acceptForSession", "Allow for session", approvalKind = "allow_always")
        assertEquals(R.string.codex_chat_ui_allow_for_session, executionApprovalChoiceLabelRes(allow))
        assertEquals("acceptForSession", allow.id)
        val cancel = AgentControlChoice("cancel", "Cancel turn", approvalKind = "reject_always")
        assertEquals(R.string.agclio_chat_codex_approval_decline_stop, executionApprovalChoiceLabelRes(cancel))
        assertNull(executionApprovalChoiceLabelRes(allow.copy(label = "Allow for this custom scope")))
    }

    @Test fun nativePairPreservesExactDecisionAndSessionIds() {
        val choices = listOf(
            AgentControlChoice("accept", "Allow", approvalKind = "allow_once"),
            AgentControlChoice("acceptForSession", "Allow for session", approvalKind = "allow_always"),
            AgentControlChoice("decline", "Decline", approvalKind = "reject_once"),
            AgentControlChoice("cancel", "Cancel turn", approvalKind = "reject_always")
        )
        val actions = standardPermissionChoices(choices, "item/commandExecution/requestApproval")!!
        assertEquals("accept", actions.allow.id)
        assertEquals("decline", actions.deny.id)
        assertEquals("acceptForSession", actions.session?.id)
        assertNull(standardPermissionChoices(choices.filterNot { it.id == "decline" }, "item/commandExecution/requestApproval"))
        assertNull(standardPermissionChoices(choices, "custom")?.session)
    }

    @Test fun alwaysChoiceWithoutExplicitNativeSessionScopeStaysSeparate() {
        val choices = listOf(
            AgentControlChoice("once", "Allow once", approvalKind = "allow_once"),
            AgentControlChoice("always", "Always allow", approvalKind = "allow_always"),
            AgentControlChoice("reject", "Reject", approvalKind = "reject_once")
        )
        val actions = standardPermissionChoices(choices, "permission")!!
        assertEquals("once", actions.allow.id)
        assertEquals("reject", actions.deny.id)
        assertNull(actions.session)
    }

    @Test fun planAndCustomOptionsRemainNative() {
        val plan = listOf(
            AgentControlChoice("plan:acceptEdits", "Approve plan and accept edits", approvalKind = "allow_once"),
            AgentControlChoice("plan:default", "Approve plan and review edits", approvalKind = "allow_once"),
            AgentControlChoice("keep_planning", "Keep planning", approvalKind = "reject_once")
        )
        assertNull(standardPermissionChoices(plan, "can_use_tool"))
        assertNull(standardPermissionChoices(listOf(
            AgentControlChoice("submit", "Submit", approvalKind = "custom"),
            AgentControlChoice("cancel", "Cancel", approvalKind = "custom")
        ), "question"))
    }
}
