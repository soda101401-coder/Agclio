package ai.antigem.data.agent.openai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SiwcArtifactReuseTest {
    @Test fun readOnlyExistingArtifactsByIdWithBoundedChunks() {
        val saved = SiwcWorkArtifact("a", "report.md", "x".repeat(11_999) + "😀" + "tail")
        val args = buildJsonObject { put("id", "a"); put("offset", 0) }
        val first = Json.parseToJsonElement(SiwcWorkTools.readArtifact(args, listOf(saved))).jsonObject
        assertEquals(11_999, first["next_offset"]!!.jsonPrimitive.int)
        val second = Json.parseToJsonElement(SiwcWorkTools.readArtifact(buildJsonObject {
            put("id", "a"); put("offset", 11_999)
        }, listOf(saved))).jsonObject
        assertEquals("😀tail", second["content"]!!.jsonPrimitive.content)
        assertTrue(runCatching { SiwcWorkTools.readArtifact(args, emptyList()) }.isFailure)
    }
    @Test fun instructionsUseOfficialField() {
        val request = SiwcProtocol.requestBody("m", listOf(SiwcMessage("user", "query")), "Use British English")
        assertEquals("Use British English", request["instructions"]!!.jsonPrimitive.content)
        assertFalse(request.containsKey("tools"))
    }
}
