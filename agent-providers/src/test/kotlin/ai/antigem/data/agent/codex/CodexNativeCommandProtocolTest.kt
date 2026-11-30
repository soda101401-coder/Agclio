package ai.antigem.data.agent.codex

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CodexNativeCommandProtocolTest {
    @Test fun nativeParamsUseOneIdAndConfiguredPolicy() {
        val p = CodexNativeCommandProtocol.start("id", listOf("printf", "x"), "/root", true, 24, 80, 8000)
        assertEquals(JsonPrimitive("id"), p["processId"])
        assertEquals(JsonPrimitive(true), p["streamStdin"])
        assertEquals(JsonPrimitive(true), p["streamStdoutStderr"])
        assertEquals(JsonPrimitive(80), (p["size"] as JsonObject)["cols"])
        assertFalse(p.containsKey("sandboxPolicy"))
        assertFalse(p.containsKey("permissionProfile"))
        assertFalse(CodexNativeCommandProtocol.start("id", listOf("true"), "/", false, 1, 1, 1000).containsKey("size"))
    }

    @Test fun outputBelongsOnlyToExactProcess() {
        val p = Json.parseToJsonElement("""{"processId":"a","stream":"stderr","deltaBase64":"eA==","capReached":false}""").jsonObject
        assertEquals(CodexNativeCommandEvent.Output("stderr", "eA==", false), CodexNativeCommandProtocol.output(p, "a"))
        assertNull(CodexNativeCommandProtocol.output(p, "b"))
        assertNull(CodexNativeCommandProtocol.output(JsonObject(p - "capReached"), "a"))
    }

    @Test fun completionRequiresAppliedNativeBoundary() {
        assertFalse(CodexNativeCommandProtocol.covers(null, 8))
        assertFalse(CodexNativeCommandProtocol.covers(7, 8))
        assertTrue(CodexNativeCommandProtocol.covers(8, 8))
        assertTrue(CodexNativeCommandProtocol.covers(9, 8))
        assertEquals(23, CodexNativeCommandProtocol.exitCode(buildJsonObject { put("exitCode", 23) }))
        assertNull(CodexNativeCommandProtocol.exitCode(buildJsonObject { put("exitCode", "23") }))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnboundedTimeout() {
        CodexNativeCommandProtocol.start("id", listOf("true"), "/", false, 1, 1, Int.MAX_VALUE)
    }
}
