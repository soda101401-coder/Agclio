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
}
