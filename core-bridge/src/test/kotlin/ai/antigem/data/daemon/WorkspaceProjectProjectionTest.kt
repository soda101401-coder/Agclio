package ai.antigem.data.daemon

import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceProjectProjectionTest {
    @Test fun registryOrderAndAliasesWinOverConversationNames() {
        val registry = listOf(
            ProjectItem("My alias", "/host/projects/z", isCustom = true),
            ProjectItem("Second", "/host/projects/a"),
        )
        val projected = mergeProjects(
            conversations = listOf(
                Conversation(id = "a", workspaceUri = "file:///guest/projects/a/"),
                Conversation(id = "z", workspaceUri = "file:///guest/projects/z/"),
                Conversation(id = "extra", workspaceUri = "file:///guest/projects/extra/"),
            ),
            daemonProjects = registry,
            activeProject = ProjectItem("Stale alias", "/guest/projects/z"),
            normalizePath = { it.replace("/guest/projects", "/host/projects") },
        )
        assertEquals(registry + ProjectItem("extra", "/host/projects/extra"), projected)
    }

    @Test fun presentationPathAndFallbackExistenceAreSeparate() {
        val registry = listOf(ProjectItem("Saved", "/host/projects/saved", isCustom = true))
        val projected = mergeProjects(
            conversations = listOf(Conversation(id = "old", workspaceUri = "file:///gone")),
            daemonProjects = registry,
            activeProject = ProjectItem("Missing", "/gone"),
            normalizePath = { it },
            normalizeFallbackPath = { if (it == "/gone") "" else error("registry entry was re-probed") },
        )
        assertEquals(registry, projected)
    }
}
