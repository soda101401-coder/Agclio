package ai.antigem.data.agent.openai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SiwcWorkToolsTest {
    private fun artifact(name: String, content: String) = buildJsonObject {
        put("filename", name); put("content", content)
    }
    @Test fun artifactCreatesRealContentAndDistinctVersions() {
        val first = SiwcWorkTools.artifact(artifact("report.md", "# Report"), emptyList())
        val second = SiwcWorkTools.artifact(artifact("report.md", "# Revised"), listOf(first))
        assertEquals("text/markdown", first.mimeType)
        assertEquals("# Report", first.content)
        assertNotEquals(first.id, second.id)
    }
    @Test fun rejectsPathsUnsupportedFormatsAndInvalidJson() {
        for (name in listOf("../a.md", "/a.md", "a.docx", "a.pdf", "a.exe")) {
            assertTrue(runCatching { SiwcWorkTools.artifact(artifact(name, "x"), emptyList()) }.isFailure)
        }
        assertTrue(runCatching { SiwcWorkTools.artifact(artifact("a.json", "not json"), emptyList()) }.isFailure)
    }
    @Test fun planUsesSharedStepModel() {
        val args = Json.parseToJsonElement("""{"steps":[{"text":"Research","status":"completed"},{"text":"Write","status":"in_progress"}]}""").jsonObject
        assertEquals("completed", SiwcWorkTools.plan(args).first().status)
        assertEquals("Write", SiwcWorkTools.plan(args).last().text)
    }
}
