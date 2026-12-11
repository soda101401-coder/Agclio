package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeDraftWorkspaceTest {
    @Test fun selectionReplacesHomeAndClearingRemovesBothFields() {
        for (agent in listOf(AgentKind.CODEX, AgentKind.OPENCODE)) {
            val draft = Conversation(agent = agent, workingDirectory = "/root", workspaceUri = "file:///root")
            val directory = "/opt/agclio/projects/Agclio-latest"
            val bound = draft.withDraftWorkspace("file://$directory/")
            assertEquals(draft.id, bound.id)
            assertEquals(directory, bound.workingDirectory)
            assertEquals("file://$directory", bound.workspaceUri)
            assertEquals(bound, bound.withDraftWorkspace(directory))
            assertEquals("", bound.withDraftWorkspace("").workspaceUri)
            assertNull(bound.withDraftWorkspace("").workingDirectory)
        }
    }
}
