package ai.antigem.data.remote

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ExternalMcpGatewayTest {
    private val gateway = ExternalMcpGateway
    private val checkCalls = AtomicInteger()
    private lateinit var store: InMemoryExternalMcpStore
    private lateinit var bridge: FakeAgentBridge
    private lateinit var url: String
    private lateinit var key: String

    private class FakeAgentBridge : ExternalMcpAgentBridge {
        var lastPrompt: String? = null
        var lastAgent: String? = null
        var lastSessionId: String? = null
        var lastWaitSeconds: Int? = null
        var stoppedIds = mutableListOf<String>()
        var beforeDispatch: (() -> Unit)? = null

        override fun call(operation: String, args: kotlinx.serialization.json.JsonObject, authorized: () -> Boolean): kotlinx.serialization.json.JsonObject {
            beforeDispatch?.invoke()
            check(authorized())
            fun str(key: String) = args[key]?.jsonPrimitive?.content
            fun result(text: String) = Json.parseToJsonElement(text).jsonObject
            return when (operation) {
                "status" -> result("""{"status":"ready","ready_agents":1,"active_sessions":1}""")
                "list_agents" -> result("""{"agents":[{"id":"codex","name":"Codex","ready":true,"status":"ready","is_default":true},{"id":"claude","name":"Claude Code","ready":false,"status":"signed_out","is_default":false}]}""")
                "list_sessions" -> {
                    val all = result("""{"sessions":[{"session_id":"sess-1","title":"Build check","agent":"codex","status":"running","updated_at":2000,"preview":"Running tests"},{"session_id":"sess-2","title":"Morning brief","agent":"claude","status":"idle","updated_at":1000,"preview":"Summary ready"}]}""")
                    kotlinx.serialization.json.JsonObject(mapOf("sessions" to kotlinx.serialization.json.JsonArray(all["sessions"]!!.jsonArray.take(args["limit"]!!.jsonPrimitive.int))))
                }
                "get_session" -> {
                    check(str("session_id") == "sess-1")
                    result("""{"session_id":"sess-1","title":"Build check","agent":"codex","status":"waiting_approval","phase":"waiting_approval","latest_reply":"Need permission to run gradle.","pending_prompt":"./gradlew test","updated_at":2500}""")
                }
                "run_agent" -> {
                    lastPrompt = str("prompt"); lastAgent = str("agent"); lastSessionId = str("session_id")
                    lastWaitSeconds = args["wait_seconds"]!!.jsonPrimitive.int
                    check(!str("request_id").isNullOrBlank())
                    kotlinx.serialization.json.buildJsonObject {
                        put("session_id", kotlinx.serialization.json.JsonPrimitive(lastSessionId ?: "sess-new"))
                        put("agent", kotlinx.serialization.json.JsonPrimitive(lastAgent ?: "codex"))
                        put("status", kotlinx.serialization.json.JsonPrimitive(if(lastWaitSeconds == 0) "running" else "idle"))
                        if(lastWaitSeconds != 0) put("reply", kotlinx.serialization.json.JsonPrimitive("Done: $lastPrompt"))
                    }
                }
                "stop_session" -> {
                    val id = checkNotNull(str("session_id")); stoppedIds.add(id)
                    kotlinx.serialization.json.buildJsonObject {
                        put("session_id", kotlinx.serialization.json.JsonPrimitive(id))
                        put("stopped", kotlinx.serialization.json.JsonPrimitive(id == "sess-1"))
                        put("message", kotlinx.serialization.json.JsonPrimitive("Stop requested"))
                    }
                }
                else -> error("Unsupported operation")
            }
        }

    }

    private fun awaitStarted() {
        val deadline = System.nanoTime() + 4_000_000_000L
        while (gateway.state.value.starting && System.nanoTime() < deadline) Thread.sleep(10)
    }

    @Before
    fun start() {
        checkCalls.set(0)
        store = InMemoryExternalMcpStore(port = 0, allowReadSessions = true, allowDriveAgent = false)
        bridge = FakeAgentBridge()
        gateway.configureForTest(store, bridge) { checkCalls.incrementAndGet(); true }
        assertNull(gateway.state.value.url)
        gateway.start(preferredPort = 0)
        awaitStarted()
        url = checkNotNull(gateway.state.value.url)
        assertEquals("127.0.0.1", URI(url).host)
        key = checkNotNull(gateway.authorizationForCopy())
    }

    @After
    fun stop() {
        gateway.stop(persistDisabled = false)
    }

    private fun request(
        body: String,
        auth: String? = key,
        status: Int = 200,
        extra: Pair<String, String>? = null,
        suffix: String = "",
        method: String = "POST"
    ): String {
        val conn = URI(url + suffix).toURL().openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 2000
            conn.readTimeout = 3000
            conn.requestMethod = method
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            if (auth != null) conn.setRequestProperty("Authorization", auth)
            if (extra != null) conn.setRequestProperty(extra.first, extra.second)
            if (method == "POST") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            assertEquals(status, conn.responseCode)
            if (status >= 400 || status == 204) "" else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun rawHttp(rawRequest: String): Pair<Int, String> {
        val uri = URI(url)
        Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().apply {
                write(rawRequest.toByteArray())
                flush()
            }
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val statusLine = reader.readLine() ?: error("Empty response")
            val code = statusLine.split(' ')[1].toInt()
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(':').trim().toInt()
                }
            }
            val bodyChars = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = reader.read(bodyChars, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            return code to String(bodyChars, 0, read)
        }
    }

    private fun extractToolText(rpcResponse: String): String {
        val root = Json.parseToJsonElement(rpcResponse).jsonObject
        val content = root["result"]!!.jsonObject["content"]!!.jsonArray
        return content[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    private val listReq = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
    private fun callReq(name: String, argsJson: String = "{}") =
        """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}"""

    @Test
    fun handshakeSessionHeaderAndMethods() {
        for (version in listOf("2025-03-26", "2025-06-18", "2025-11-25")) {
            val init = """{"jsonrpc":"2.0","id":"a","method":"initialize","params":{"protocolVersion":"$version","clientInfo":{"name":"mock","version":"1"},"capabilities":{}}}"""
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", key)
                conn.doOutput = true
                conn.outputStream.use { it.write(init.toByteArray()) }
                assertEquals(200, conn.responseCode)
                val sessionHeader = conn.getHeaderField("Mcp-Session-Id")
                assertFalse(sessionHeader.isNullOrBlank())
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                assertTrue(body.contains(version))
            } finally {
                conn.disconnect()
            }
        }
        assertTrue(gateway.state.value.connected)
        assertEquals("", request("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", status = 202))
        val statusText = extractToolText(request(callReq("agclio_status"), extra = "Mcp-Session-Id" to "client-sess-1"))
        val statusJson = Json.parseToJsonElement(statusText).jsonObject
        assertEquals("ready", statusJson["status"]!!.jsonPrimitive.content)
        assertEquals(1, statusJson["ready_agents"]!!.jsonPrimitive.int)
        assertEquals(1, statusJson["active_sessions"]!!.jsonPrimitive.int)

        request("", method = "GET", status = 405)
        request("", method = "DELETE", status = 204)
    }

    @Test
    fun chunkedTransferEncodingSupportedAndBounded() {
        val uri = URI(url)
        val part1 = """{"jsonrpc":"2.0","id":7,"""
        val part2 = """"method":"ping"}"""
        val rawChunked = buildString {
            append("POST /mcp HTTP/1.1\r\n")
            append("Host: 127.0.0.1:${uri.port}\r\n")
            append("Authorization: $key\r\n")
            append("Content-Type: application/json\r\n")
            append("Transfer-Encoding: chunked\r\n\r\n")
            append("${part1.length.toString(16)}\r\n$part1\r\n")
            append("${part2.length.toString(16)}\r\n$part2\r\n")
            append("0\r\n\r\n")
        }
        val (code, body) = rawHttp(rawChunked)
        assertEquals(200, code)
        assertTrue(body.contains(""""result":{}"""))

        // Conflicting Content-Length + Transfer-Encoding rejected with 400
        val rawSmuggle = buildString {
            append("POST /mcp HTTP/1.1\r\n")
            append("Host: 127.0.0.1:${uri.port}\r\n")
            append("Authorization: $key\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: 5\r\n")
            append("Transfer-Encoding: chunked\r\n\r\n")
            append("0\r\n\r\n")
        }
        assertEquals(400, rawHttp(rawSmuggle).first)

        // Chunked body > 64KB rejected with 413
        val oversizedChunk = " ".repeat(65537)
        val rawTooBig = buildString {
            append("POST /mcp HTTP/1.1\r\n")
            append("Host: 127.0.0.1:${uri.port}\r\n")
            append("Authorization: $key\r\n")
            append("Content-Type: application/json\r\n")
            append("Transfer-Encoding: chunked\r\n\r\n")
            append("${oversizedChunk.length.toString(16)}\r\n$oversizedChunk\r\n0\r\n\r\n")
        }
        assertEquals(413, rawHttp(rawTooBig).first)
    }

    @Test
    fun authorizationAndTransportHardening() {
        request(listReq, auth = null, status = 401)
        request(listReq, auth = "Bearer invalid", status = 401)
        request(listReq, auth = null, extra = "X-API-Key" to "ignored", status = 401)
        request(listReq, suffix = "?token=ignored", status = 400)
        request(listReq, extra = "MCP-Protocol-Version" to "unknown", status = 400)
        request(" ".repeat(65537), status = 413)
        request("not-json", status = 400)
        assertFalse(gateway.state.value.connected)
    }

    @Test
    fun readAgentAndSessionToolsAndPermissionGating() {
        // Default: allowReadSessions=true, allowDriveAgent=false
        val initialTools = request(listReq)
        assertTrue(initialTools.contains("agclio_list_agents"))
        assertTrue(initialTools.contains("agclio_list_sessions"))
        assertTrue(initialTools.contains("agclio_get_session"))
        assertFalse(initialTools.contains("agclio_run_agent"))
        assertFalse(initialTools.contains("agclio_stop_session"))

        val agentsJson = Json.parseToJsonElement(extractToolText(request(callReq("agclio_list_agents")))).jsonObject
        assertEquals(2, agentsJson["agents"]!!.jsonArray.size)

        val sessionsJson = Json.parseToJsonElement(
            extractToolText(request(callReq("agclio_list_sessions", """{"limit":1}""")))
        ).jsonObject
        assertEquals(1, sessionsJson["sessions"]!!.jsonArray.size)
        assertEquals("sess-1", sessionsJson["sessions"]!!.jsonArray[0].jsonObject["session_id"]!!.jsonPrimitive.content)

        // Invalid limit rejected
        assertTrue(request(callReq("agclio_list_sessions", """{"limit":999}""")).contains("error"))

        val detailJson = Json.parseToJsonElement(
            extractToolText(request(callReq("agclio_get_session", """{"session_id":"sess-1"}""")))
        ).jsonObject
        assertEquals("waiting_approval", detailJson["status"]!!.jsonPrimitive.content)
        assertEquals("./gradlew test", detailJson["pending_prompt"]!!.jsonPrimitive.content)

        // Missing or unknown session_id returns error
        assertTrue(request(callReq("agclio_get_session", "{}")).contains("error"))
        assertTrue(request(callReq("agclio_get_session", """{"session_id":"missing"}""")).contains("error"))

        // Turning off allowReadSessions blocks read tools
        gateway.setAllowReadSessions(false)
        assertFalse(request(listReq).contains("agclio_list_agents"))
        assertTrue(request(callReq("agclio_list_agents")).contains("error"))
        assertTrue(request(callReq("agclio_list_sessions")).contains("error"))
        assertTrue(request(callReq("agclio_get_session", """{"session_id":"sess-1"}""")).contains("error"))
    }

    @Test
    fun driveAgentToolsValidationAndGating() {
        // Blocked while allowDriveAgent=false
        assertTrue(request(callReq("agclio_run_agent", """{"prompt":"hi"}""")).contains("error"))
        assertTrue(request(callReq("agclio_stop_session", """{"session_id":"sess-1"}""")).contains("error"))

        gateway.setAllowDriveAgent(true)
        val tools = request(listReq)
        assertTrue(tools.contains("agclio_run_agent"))
        assertTrue(tools.contains("agclio_stop_session"))

        // Validation checks
        assertTrue(request(callReq("agclio_run_agent", """{"prompt":"   "}""")).contains("error"))
        assertTrue(request(callReq("agclio_run_agent", """{"prompt":"hi","wait_seconds":30}""")).contains("error"))
        assertTrue(request(callReq("agclio_run_agent", """{"prompt":"hi","unknown":1}""")).contains("error"))

        // Valid run
        val runJson = Json.parseToJsonElement(
            extractToolText(
                request(
                    callReq(
                        "agclio_run_agent",
                        """{"prompt":"summarize PR","agent":"codex","session_id":"sess-1","wait_seconds":5}"""
                    )
                )
            )
        ).jsonObject
        assertEquals("sess-1", runJson["session_id"]!!.jsonPrimitive.content)
        assertEquals("codex", runJson["agent"]!!.jsonPrimitive.content)
        assertEquals("idle", runJson["status"]!!.jsonPrimitive.content)
        assertEquals("Done: summarize PR", runJson["reply"]!!.jsonPrimitive.content)
        assertEquals("summarize PR", bridge.lastPrompt)
        assertEquals(5, bridge.lastWaitSeconds)

        // Valid stop
        val stopJson = Json.parseToJsonElement(
            extractToolText(request(callReq("agclio_stop_session", """{"session_id":"sess-1"}""")))
        ).jsonObject
        assertTrue(stopJson["stopped"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("sess-1"), bridge.stoppedIds)
    }

    @Test
    fun permissionRevokedBeforeHostAdmissionDoesNotDispatch() {
        gateway.setAllowDriveAgent(true)
        bridge.beforeDispatch = { gateway.setAllowDriveAgent(false) }
        assertTrue(request(callReq("agclio_run_agent", """{"prompt":"must not run","request_id":"stable"}""")).contains("error"))
        assertNull(bridge.lastPrompt)
        assertFalse(gateway.state.value.allowDriveAgent)
    }

    @Test
    fun unconfirmedRunKeepsRequestIdForPollInsteadOfReplay() {
        gateway.setAllowDriveAgent(true)
        bridge.beforeDispatch = { error("transport interrupted") }
        val result = Json.parseToJsonElement(extractToolText(request(callReq("agclio_run_agent",
            """{"prompt":"request","request_id":"stable-external-intent"}""")))).jsonObject
        assertEquals("unknown", result["status"]!!.jsonPrimitive.content)
        assertEquals("stable-external-intent", result["request_id"]!!.jsonPrimitive.content)
        assertNull(bridge.lastPrompt)
    }

    @Test
    fun individualPermissionChecks() {
        for (check in ExternalMcpGateway.Check.entries) {
            val req = callReq(check.tool)
            assertTrue(request(req).contains("error"))
            gateway.allowCheck(check, true)
            assertTrue(request(listReq).contains(check.tool))
            assertTrue(request(req).contains(check.label + "=true"))
            gateway.allowCheck(check, false)
            assertFalse(request(listReq).contains(check.tool))
            assertTrue(request(req).contains("error"))
        }
        assertEquals(3, checkCalls.get())
    }

    @Test
    fun persistentTokenRotationAndPortFallback() {
        val originalToken = key
        // Restarting preserves persisted token
        gateway.stop(persistDisabled = false)
        assertTrue(store.enabled)
        gateway.autoStartIfEnabled()
        awaitStarted()
        assertEquals(originalToken, gateway.authorizationForCopy())
        url = checkNotNull(gateway.state.value.url)

        // Rotation revokes old token immediately and persists new one
        gateway.rotate()
        val rotated = checkNotNull(gateway.authorizationForCopy())
        assertNotEquals(originalToken, rotated)
        assertEquals(rotated, store.token)
        request(listReq, auth = originalToken, status = 401)
        assertTrue(request(listReq, auth = rotated, status = 200).contains("agclio_status"))

        // If preferred port is occupied, falls back cleanly to ephemeral port
        gateway.stop(persistDisabled = false)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { occupied ->
            gateway.start(preferredPort = occupied.localPort)
            awaitStarted()
            val boundPort = checkNotNull(gateway.state.value.port)
            assertNotEquals(occupied.localPort, boundPort)
            assertTrue(boundPort > 0)
        }
    }
}
