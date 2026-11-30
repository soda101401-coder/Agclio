package ai.antigem.data.agent.openai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class SiwcProjectPolicyTest {
    private fun project() = SiwcWorkProject(UUID.randomUUID().toString(), "Research", "Use primary sources")
    @Test fun projectAndConversationInstructionsAreExplicit() {
        val p = project()
        assertEquals("Project instructions:\nUse primary sources\n\nConversation instructions:\nWrite Chinese",
            SiwcProjectPolicy.instructions(p, "Write Chinese"))
        assertNull(SiwcProjectPolicy.instructions(null, ""))
    }
    @Test fun promotionIsExplicitAndVersioned() {
        val p = project()
        val file = SiwcWorkArtifact("version-a", "report.md", "# Findings")
        val promoted = SiwcProjectPolicy.promote(p, file)
        assertTrue(p.sources.isEmpty())
        assertEquals(listOf(file), promoted.sources)
        assertTrue(runCatching { SiwcProjectPolicy.promote(promoted, file) }.isFailure)
        assertTrue(project().sources.isEmpty())
    }
    @Test fun sourceToolsOnlyAdvertisedInsideProject() {
        assertFalse(SiwcWorkTools.namespace().toString().contains("read_project_source"))
        assertTrue(SiwcWorkTools.namespace(true).toString().contains("read_project_source"))
        val args = buildJsonObject { put("id", "other-project"); put("offset", 0) }
        assertTrue(runCatching { SiwcWorkTools.readArtifact(args, emptyList()) }.isFailure)
    }
}
