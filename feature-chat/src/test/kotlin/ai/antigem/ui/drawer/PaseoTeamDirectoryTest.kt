package ai.antigem.ui.drawer

import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaseoTeamDirectoryTest {
    private fun agent(id: String, parent: String? = null, paseo: Boolean = true) =
        Conversation(id = id, sessionId = id, title = id, workspaceUri = "file:///test",
            paseo = paseo, paseoParentAgentId = parent)

    @Test fun standaloneAgentsAndDraftsAreNotTeams() {
        assertTrue(buildPaseoTeams(listOf(agent("solo"), agent("paseo-draft:one"), agent("native", paseo = false))).isEmpty())
    }

    @Test fun nestedMembersAreGroupedUnderThePersistedRoot() {
        val team = buildPaseoTeams(listOf(agent("root"), agent("child", "root"), agent("grandchild", "child"), agent("solo"))).single()
        assertEquals("root", team.root.id)
        assertEquals(listOf("root", "child", "grandchild"), team.members.map { it.conversation.id })
        assertEquals(listOf(0, 1, 2), team.members.map { it.depth })
    }

    @Test fun missingParentsAndCyclesDoNotInventTeams() {
        assertTrue(buildPaseoTeams(listOf(agent("missing", "not-found"), agent("a", "b"), agent("b", "a"), agent("self", "self"))).isEmpty())
    }
}
