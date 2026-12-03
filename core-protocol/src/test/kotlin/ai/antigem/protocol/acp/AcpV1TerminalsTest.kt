package ai.antigem.protocol.acp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AcpV1TerminalsTest {
    private class Handler : AcpV1TerminalHandler {
        var request: AcpTerminalCreate? = null
        val calls = mutableListOf<String>()
        override suspend fun create(request: AcpTerminalCreate): String {
            this.request = request
            return "owned"
        }
        override suspend fun output(sessionId: String, terminalId: String): AcpTerminalOutput {
            calls += "output:$sessionId:$terminalId"
            return AcpTerminalOutput("中文", true)
        }
        override suspend fun waitForExit(sessionId: String, terminalId: String): AcpTerminalExit {
            calls += "wait:$sessionId:$terminalId"
            return AcpTerminalExit(23)
        }
        override suspend fun kill(sessionId: String, terminalId: String) { calls += "kill:$sessionId:$terminalId" }
        override suspend fun release(sessionId: String, terminalId: String) { calls += "release:$sessionId:$terminalId" }
        override fun close() { calls += "close" }
    }

    private fun request(params: String) = buildJsonObject { put("params", Json.parseToJsonElement(params)) }

    @Test fun preservesArgvEnvironmentAndOptionalFields() = runBlocking {
        val handler = Handler()
        val response = AcpV1Terminals.dispatch(handler, "terminal/create", request(
            """{"sessionId":"s","command":"git","args":["status","a b",""],"env":[{"name":"LANG","value":"C.UTF-8"}],"cwd":"/workspace","outputByteLimit":4}"""))
        assertEquals(JsonPrimitive("owned"), response["terminalId"])
        assertEquals(AcpTerminalCreate("s", "git", listOf("status", "a b", ""), mapOf("LANG" to "C.UTF-8"),
            "/workspace", 4L), handler.request)
    }

    @Test fun rejectsMalformedRequestsBeforeDispatch() = runBlocking {
        val handler = Handler()
        for (fields in listOf(
            """"cwd":"relative"""",
            """"args":[true]""",
            """"outputByteLimit":-1""",
            """"env":[{"name":"A","value":"x"},{"name":"A","value":"y"}]"""
        )) {
            val result = runCatching {
                AcpV1Terminals.dispatch(handler, "terminal/create",
                    request("""{"sessionId":"s","command":"test",$fields}"""))
            }
            assertEquals(-32602, (result.exceptionOrNull() as AcpTerminalRequestException).code)
            assertNull(handler.request)
        }
    }

    @Test fun allFourExistingTerminalMethodsPreserveSessionIdentity() = runBlocking {
        val handler = Handler()
        val req = request("""{"sessionId":"s","terminalId":"owned"}""")
        val output = AcpV1Terminals.dispatch(handler, "terminal/output", req)
        assertEquals(JsonPrimitive("中文"), output["output"])
        assertEquals(JsonPrimitive(true), output["truncated"])
        assertFalse("exitStatus" in output)
        val exit = AcpV1Terminals.dispatch(handler, "terminal/wait_for_exit", req)
        assertEquals(JsonPrimitive(23), exit["exitCode"])
        assertEquals(JsonNull, exit["signal"])
        AcpV1Terminals.dispatch(handler, "terminal/kill", req)
        AcpV1Terminals.dispatch(handler, "terminal/release", req)
        assertEquals(listOf("output:s:owned", "wait:s:owned", "kill:s:owned", "release:s:owned"), handler.calls)
    }
}
