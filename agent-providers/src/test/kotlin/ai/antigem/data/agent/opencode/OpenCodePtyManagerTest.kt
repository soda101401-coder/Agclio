package ai.antigem.data.agent.opencode

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class OpenCodePtyManagerTest {
    private fun response(data: String, directory: String = "/work") =
        Json.parseToJsonElement("""{"location":{"directory":"$directory"},"data":$data}""")
    private val entry = """{"id":"pty_a","title":"shell","command":"/bin/sh","args":[],"cwd":"/work","pid":42,"status":"exited","exitCode":23}"""

    @Test fun parsesScopedInventoryIncludingExited() {
        val info = OpenCodePtyProtocol.list(response("[$entry]"), "/work").single()
        assertEquals("pty_a", info.id)
        assertFalse(info.running)
        assertEquals(23, info.exitCode)
        assertTrue(runCatching { OpenCodePtyProtocol.list(response("[$entry]", "/other"), "/work") }.isFailure)
        assertTrue(runCatching { OpenCodePtyProtocol.list(response("[$entry,$entry]"), "/work") }.isFailure)
    }

    @Test fun removeChecksExactIdentityAndDoesNotRetry() = runBlocking {
        val calls = mutableListOf<String>()
        val manager = OpenCodePtyManager("/work", "generation") { method, path, _ ->
            calls += "$method $path"
            if (method == "GET") response(entry) else JsonNull
        }
        val info = OpenCodePtyProtocol.single(response(entry), "/work")
        assertTrue(runCatching { manager.remove(info.copy(pid = 43)) }.isFailure)
        assertEquals(listOf("GET /pty/pty_a"), calls)
        calls.clear()
        manager.remove(info)
        assertEquals(listOf("GET /pty/pty_a", "DELETE /pty/pty_a"), calls)
    }
}
