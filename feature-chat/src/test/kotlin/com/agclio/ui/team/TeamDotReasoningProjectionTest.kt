package com.agclio.ui.team

import com.agclio.data.agent.AgentControlChoice
import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeamDotReasoningProjectionTest {
    private val owner = TeamDotReasoningOwner(AgentKind.CODEX, "sol", "account-profile", "linux",
        "runtime-identity", Any(), "account-a")
    private val directory = TeamDotReasoningOption(owner, "effort", "Effort", "low",
        listOf(AgentControlChoice("low", "Low"), AgentControlChoice("high", "High")))

    @Test fun manualDotChoiceWinsOverDeveloperNativeDefault() {
        assertEquals("high", directory.projectDotSelection(owner, "effort", "high")?.selectedChoiceId)
        assertEquals("low", directory.projectDotSelection(owner, "effort", "low")?.selectedChoiceId)
    }

    @Test fun autoAndUnknownNeverInventNativeSelection() {
        assertEquals("", directory.projectDotSelection(owner, "", "")?.selectedChoiceId)
        assertEquals("", directory.projectDotSelection(owner, "effort", "unknown")?.selectedChoiceId)
        assertEquals("", directory.projectDotSelection(owner, "different-option", "high")?.selectedChoiceId)
    }

    @Test fun lateDirectoryIsNeverBorrowedByOtherModelOrOwner() {
        val otherOwners = listOf(owner.copy(modelId = "other"), owner.copy(agent = AgentKind.CLAUDE),
            owner.copy(profile = "other-profile"), owner.copy(runtimeId = "other-runtime"),
            owner.copy(runtimeIdentity = "new-identity"), owner.copy(host = Any()), owner.copy(account = "account-b"))
        otherOwners.forEach { assertNull(directory.projectDotSelection(it, "effort", "high")) }
        assertNull(directory.projectDotSelection(null, "effort", "high"))
    }
}
