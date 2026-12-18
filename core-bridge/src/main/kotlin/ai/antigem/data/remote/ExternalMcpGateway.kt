package ai.antigem.data.remote

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

/**
 * Local loopback-only MCP Streamable HTTP server for external on-device clients (e.g. Super XiaoAi).
 * Binds strictly to 127.0.0.1 with constant-time Bearer token authentication, persisted port/token,
 * and opt-in permission switches for agent inspection and execution.
 */
object ExternalMcpGateway {
    const val DEFAULT_PORT = 18923
    private const val MAX_HEADER_BYTES = 8192
    private const val MAX_BODY_BYTES = 65536
    private const val MAX_JSON_NESTING_TOKENS = 512
    private const val HEADER_READ_TIMEOUT_MS = 4_000
    private const val HEADER_DEADLINE_NS = 5_000_000_000L
    private const val DEFAULT_SESSION_LIMIT = 10
    private const val MAX_SESSION_LIMIT = 50
    private const val DEFAULT_WAIT_SECONDS = 10
    private const val MAX_WAIT_SECONDS = 25
    private const val MAX_WORKERS = 4

    enum class Check(val tool: String, val label: String, val description: String) {
        ALARM("agclio_check_exact_alarm", "canScheduleExactAlarms", "Check Agclio exact-alarm permission."),
        NOTIFICATIONS("agclio_check_notifications", "notificationsEnabled", "Check Agclio notification permission."),
        BATTERY("agclio_check_battery", "ignoringBatteryOptimizations", "Check Agclio battery optimization exemption.")
    }

    data class State(
        val url: String? = null,
        val port: Int? = null,
        val starting: Boolean = false,
        val failed: Boolean = false,
        val checks: Set<Check> = emptySet(),
        val allowReadSessions: Boolean = true,
        val allowDriveAgent: Boolean = false,
        val connected: Boolean = false
    )

    private val current = MutableStateFlow(State())
    val state = current.asStateFlow()

    private var server: ServerSocket? = null
    private var workers: ExecutorService? = null
    private var generation = 0L
    private var authorization = ""
    private var mcpSessionId = ""
    private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")

    @Volatile private var store: ExternalMcpStore = InMemoryExternalMcpStore()
    @Volatile private var agentBridge: ExternalMcpAgentBridge? = null
    @Volatile private var permissionChecker: ((Check) -> Boolean)? = null

    private fun newKey() = "Bearer " + ByteArray(32).also(SecureRandom()::nextBytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    @Synchronized
    fun configure(
        context: Context,
        agentBridge: ExternalMcpAgentBridge? = null,
        checkPermission: ((Check) -> Boolean)? = null
    ) {
        if (store is InMemoryExternalMcpStore) {
            store = AndroidExternalMcpStore(context)
        }
        if (agentBridge != null) this.agentBridge = agentBridge
        if (checkPermission != null) this.permissionChecker = checkPermission
        syncStateFromStore()
    }

    @Synchronized
    internal fun configureForTest(
        store: ExternalMcpStore,
        agentBridge: ExternalMcpAgentBridge? = null,
        checkPermission: ((Check) -> Boolean)? = null
    ) {
        stop(persistDisabled = false)
        this.store = store
        this.agentBridge = agentBridge
        this.permissionChecker = checkPermission
        syncStateFromStore()
    }

    @Synchronized
    fun autoStartIfEnabled() {
        syncStateFromStore()
        if (store.enabled && server == null && !current.value.starting) {
            start(persistEnabled = false)
        }
    }

    @Synchronized
    fun start(
        checkPermission: ((Check) -> Boolean)? = null,
        preferredPort: Int? = null,
        persistEnabled: Boolean = true
    ) {
        if (checkPermission != null) permissionChecker = checkPermission
        if (persistEnabled) store.enabled = true
        if (preferredPort != null && preferredPort in 1024..65535) store.port = preferredPort
        if (server != null || current.value.starting) return

        val ticket = ++generation
        val requestedPort = preferredPort ?: store.port
        current.value = current.value.copy(
            starting = true,
            failed = false,
            checks = store.allowedChecks,
            allowReadSessions = store.allowReadSessions,
            allowDriveAgent = store.allowDriveAgent
        )
        val workerSeq = AtomicInteger(1)
        val pool = Executors.newFixedThreadPool(MAX_WORKERS) { runnable ->
            Thread(runnable, "Agclio-MCP-worker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        workers = pool

        thread(name = "Agclio-MCP-accept", isDaemon = true) {
            try {
                openLoopbackSocket(requestedPort).use { socket ->
                    val boundPort = socket.localPort
                    val key = synchronized(this) {
                        if (ticket != generation) return@thread
                        val persisted = store.token.takeIf { it.startsWith("Bearer ") && it.length >= 39 }
                        val resolved = persisted ?: newKey().also { store.token = it }
                        server = socket
                        authorization = resolved
                        mcpSessionId = UUID.randomUUID().toString()
                        current.value = current.value.copy(
                            url = "http://127.0.0.1:$boundPort/mcp",
                            port = boundPort,
                            starting = false,
                            failed = false,
                            checks = store.allowedChecks,
                            allowReadSessions = store.allowReadSessions,
                            allowDriveAgent = store.allowDriveAgent
                        )
                        resolved
                    }
                    check(key.isNotEmpty())
                    while (!socket.isClosed) {
                        socket.soTimeout = 30_000
                        val accepted = try {
                            socket.accept()
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        try {
                            pool.execute {
                                accepted.use { client ->
                                    try {
                                        client.soTimeout = HEADER_READ_TIMEOUT_MS
                                        handle(client, boundPort, ticket)
                                    } catch (_: IOException) {
                                        // Timed out or disconnected.
                                    } catch (_: RuntimeException) {
                                        runCatching { respond(client, 400) }
                                    }
                                }
                            }
                        } catch (_: RejectedExecutionException) {
                            runCatching { accepted.close() }
                        }
                    }
                }
            } catch (_: Exception) {
                // No request data, keys or stack traces in logs.
            } finally {
                pool.shutdownNow()
                synchronized(this) {
                    if (ticket == generation) {
                        server = null
                        workers = null
                        authorization = ""
                        mcpSessionId = ""
                        current.value = current.value.copy(
                            url = null,
                            port = null,
                            starting = false,
                            failed = true,
                            connected = false
                        )
                    }
                }
            }
        }
    }

    private fun openLoopbackSocket(preferredPort: Int): ServerSocket {
        val loopback = InetAddress.getByName("127.0.0.1")
        if (preferredPort in 1024..65535) {
            runCatching {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(loopback, preferredPort), 16)
                }
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(loopback, 0), 16)
        }
    }

    @Synchronized
    fun stop(persistDisabled: Boolean = true) {
        generation++
        if (persistDisabled) store.enabled = false
        authorization = ""
        mcpSessionId = ""
        runCatching { server?.close() }
        server = null
        runCatching { workers?.shutdownNow() }
        workers = null
        current.value = State(
            checks = store.allowedChecks,
            allowReadSessions = store.allowReadSessions,
            allowDriveAgent = store.allowDriveAgent
        )
    }

    @Synchronized
    fun allowCheck(check: Check, value: Boolean) {
        val next = if (value) store.allowedChecks + check else store.allowedChecks - check
        store.allowedChecks = next
        current.value = current.value.copy(checks = next)
    }

    @Synchronized
    fun setAllowReadSessions(value: Boolean) {
        store.allowReadSessions = value
        current.value = current.value.copy(allowReadSessions = value)
    }

    @Synchronized
    fun setAllowDriveAgent(value: Boolean) {
        store.allowDriveAgent = value
        current.value = current.value.copy(allowDriveAgent = value)
    }

    @Synchronized
    fun rotate() {
        val fresh = newKey()
        store.token = fresh
        if (server != null) {
            authorization = fresh
            mcpSessionId = UUID.randomUUID().toString()
            current.value = current.value.copy(connected = false)
        }
    }

    @Synchronized
    fun authorizationForCopy(): String? = authorization.takeIf { it.isNotEmpty() && server != null }

    @Synchronized
    private fun syncStateFromStore() {
        current.value = current.value.copy(
            checks = store.allowedChecks,
            allowReadSessions = store.allowReadSessions,
            allowDriveAgent = store.allowDriveAgent
        )
    }

    @Synchronized
    private fun authorized(ticket: Long, presented: String): Boolean =
        ticket == generation && authorization.isNotEmpty() &&
            MessageDigest.isEqual(authorization.toByteArray(), presented.toByteArray())

    // One bounded request per connection. Native clients only, no browser CORS or redirects.
    private fun handle(client: Socket, boundPort: Int, ticket: Long) {
        val input = client.getInputStream().buffered()
        val start = System.nanoTime()
        var headerBudget = MAX_HEADER_BYTES
        fun withinReadDeadline() = System.nanoTime() - start < HEADER_DEADLINE_NS
        fun readLine(): String = buildString {
            while (true) {
                require(--headerBudget >= 0 && withinReadDeadline())
                val b = input.read()
                require(b >= 0)
                if (b == 13) {
                    require(input.read() == 10)
                    break
                }
                require(b in 32..126)
                append(b.toChar())
            }
        }

        val request = readLine().split(' ')
        if (request.size != 3 || request[1] != "/mcp" || request[2] != "HTTP/1.1") {
            return respond(client, 400)
        }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = readLine()
            if (header.isEmpty()) break
            val key = header.substringBefore(':').lowercase()
            require(':' in header && key.matches(Regex("[a-z0-9-]+")) && key !in headers)
            headers[key] = header.substringAfter(':').trim()
        }

        val hostHeader = headers["host"].orEmpty().lowercase()
        val validHost = hostHeader == "127.0.0.1:$boundPort" || hostHeader == "localhost:$boundPort"
        if (!validHost || "origin" in headers) return respond(client, 403)

        val auth = headers["authorization"].orEmpty()
        if (!authorized(ticket, auth)) return respond(client, 401)

        val method = request[0]
        if (method == "DELETE") {
            return respond(client, 204, sessionId = mcpSessionId)
        }
        if (method != "POST") return respond(client, 405)

        if ("content-encoding" in headers) return respond(client, 400)
        if (!headers["content-type"].orEmpty().substringBefore(';').trim().equals("application/json", true)) {
            return respond(client, 415)
        }
        if (headers["mcp-protocol-version"]?.let { it !in versions } == true) return respond(client, 400)
        val clientSessionId = headers["mcp-session-id"]
        if (clientSessionId != null && (clientSessionId.isEmpty() || clientSessionId.length > 128)) {
            return respond(client, 400)
        }

        val bodyBytes = when (val te = headers["transfer-encoding"]) {
            null -> {
                val size = headers["content-length"]?.toIntOrNull() ?: return respond(client, 411)
                if (size !in 1..MAX_BODY_BYTES) return respond(client, 413)
                readExact(input, size, ::withinReadDeadline)
            }
            else -> {
                if ("content-length" in headers) return respond(client, 400)
                if (!te.equals("chunked", ignoreCase = true)) return respond(client, 400)
                readChunkedBody(input, ::readLine, ::withinReadDeadline)
                    ?: return respond(client, 413)
            }
        }
        if (bodyBytes.isEmpty()) return respond(client, 400)

        val body = bodyBytes.decodeToString(throwOnInvalidSequence = true)
        require(body.count { it == '[' || it == '{' } <= MAX_JSON_NESTING_TOKENS)
        val req = Json.parseToJsonElement(body) as? JsonObject ?: return respond(client, 400)
        if (!authorized(ticket, auth)) return respond(client, 401)
        if (req["jsonrpc"] != JsonPrimitive("2.0")) return respond(client, 400)

        val rpcMethod = (req["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = req["id"]
        if (id == null && rpcMethod?.startsWith("notifications/") == true) {
            return respond(client, 202, sessionId = mcpSessionId)
        }
        if (id !is JsonPrimitive || (!id.isString && id.longOrNull == null)) return respond(client, 400)
        val params = req["params"] as? JsonObject

        val response = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            fun error(code: Int, message: String) {
                putJsonObject("error") {
                    put("code", code)
                    put("message", message)
                }
            }
            when (rpcMethod) {
                "initialize" -> {
                    val version = (params?.get("protocolVersion") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (version == null) error(-32602, "Missing protocolVersion")
                    else {
                        putJsonObject("result") {
                            put("protocolVersion", versions.firstOrNull { it == version } ?: versions.first())
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                            putJsonObject("serverInfo") { put("name", "Agclio"); put("version", "2.0") }
                        }
                        synchronized(this@ExternalMcpGateway) {
                            if (authorized(ticket, auth)) current.value = current.value.copy(connected = true)
                        }
                    }
                }
                "ping" -> putJsonObject("result") {}
                "tools/list" -> putJsonObject("result") {
                    putJsonArray("tools") { appendEnabledTools() }
                }
                "tools/call" -> handleToolCall(params, ticket, auth, ::error)
                else -> error(-32601, "Method not found")
            }
        }
        if (!authorized(ticket, auth)) return respond(client, 401)
        respond(client, 200, response.toString(), sessionId = mcpSessionId)
    }

    private fun readExact(
        input: java.io.InputStream,
        size: Int,
        withinDeadline: () -> Boolean
    ): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            require(withinDeadline())
            val read = input.read(bytes, offset, size - offset)
            require(read > 0)
            offset += read
        }
        return bytes
    }

    /** Returns decoded bytes, or null if the chunked payload exceeds [MAX_BODY_BYTES]. */
    private fun readChunkedBody(
        input: java.io.InputStream,
        readLine: () -> String,
        withinDeadline: () -> Boolean
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine().substringBefore(';').trim()
            val chunkSize = sizeLine.toIntOrNull(16) ?: throw IllegalArgumentException("Invalid chunk size")
            require(chunkSize >= 0)
            if (chunkSize == 0) {
                while (readLine().isNotEmpty()) {
                    // Consume optional trailers.
                }
                break
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) return null
            val chunk = readExact(input, chunkSize, withinDeadline)
            out.write(chunk)
            require(withinDeadline() && input.read() == 13 && input.read() == 10)
        }
        return out.toByteArray()
    }

    private fun JsonArrayBuilder.appendEnabledTools() {
        val snapshot = current.value
        val hasBridge = agentBridge != null

        addTool(
            name = "agclio_status",
            description = "Check local MCP gateway status, ready agents count, and active running sessions count."
        )

        if (snapshot.allowReadSessions && hasBridge) {
            addTool(
                name = "agclio_list_agents",
                description = "List available coding agents on the phone with readiness status and default flag."
            )
            addTool(
                name = "agclio_list_sessions",
                description = "List recent Agclio agent conversations.",
                properties = {
                    putJsonObject("limit") {
                        put("type", "integer")
                        put("description", "Maximum number of sessions to return (1-50, default 10).")
                        put("minimum", 1)
                        put("maximum", MAX_SESSION_LIMIT)
                    }
                }
            )
            addTool(
                name = "agclio_get_session",
                description = "Get a session's current execution status, latest assistant reply, and any pending approval/input prompt.",
                properties = {
                    putJsonObject("session_id") {
                        put("type", "string")
                        put("description", "Target conversation/session ID.")
                    }
                },
                required = listOf("session_id")
            )
        }

        if (snapshot.allowDriveAgent && hasBridge) {
            addTool(
                name = "agclio_run_agent",
                description = "Send a prompt to an Agclio agent on the phone (starts a new chat or continues an existing session).",
                properties = {
                    putJsonObject("prompt") {
                        put("type", "string")
                        put("description", "Instruction or question to send to the agent.")
                    }
                    putJsonObject("agent") {
                        put("type", "string")
                        put("description", "Optional agent id: agy, claude, opencode, codex, or dsh. Defaults to active default agent.")
                    }
                    putJsonObject("session_id") {
                        put("type", "string")
                        put("description", "Optional existing session ID to continue. Omit to start a new chat.")
                    }
                    putJsonObject("wait_seconds") {
                        put("type", "integer")
                        put("description", "Bounded wait in seconds (0-25, default 10). An unconfirmed turn returns unknown; poll agclio_get_session.")
                        put("minimum", 0)
                        put("maximum", MAX_WAIT_SECONDS)
                    }
                },
                required = listOf("prompt"),
                readOnlyHint = false,
                openWorldHint = true
            )
            addTool(
                name = "agclio_stop_session",
                description = "Stop or cancel an actively running Agclio agent session.",
                properties = {
                    putJsonObject("session_id") {
                        put("type", "string")
                        put("description", "Active session ID to stop.")
                    }
                },
                required = listOf("session_id"),
                readOnlyHint = false,
                idempotentHint = true
            )
        }

        snapshot.checks.forEach { addTool(it.tool, it.description) }
    }

    private fun JsonObjectBuilder.handleToolCall(
        params: JsonObject?,
        ticket: Long,
        auth: String,
        error: (Int, String) -> Unit
    ) {
        val toolName = (params?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return error(-32602, "Missing tool name")
        val rawArgs = params["arguments"]
        val args = when (rawArgs) {
            null -> JsonObject(emptyMap())
            is JsonObject -> rawArgs
            else -> return error(-32602, "arguments must be an object")
        }

        fun rejectUnknownKeys(allowed: Set<String>): Boolean {
            if (args.keys.any { it !in allowed }) {
                error(-32602, "Unsupported argument")
                return true
            }
            return false
        }

        val snapshot = current.value
        val bridge = agentBridge

        when (toolName) {
            "agclio_status" -> {
                if (rejectUnknownKeys(emptySet())) return
                val readyCount = runCatching { bridge?.listAgents()?.count { it.ready } ?: 0 }.getOrDefault(0)
                val activeCount = runCatching {
                    bridge?.listSessions(MAX_SESSION_LIMIT)?.count { it.status == "running" } ?: 0
                }.getOrDefault(0)
                val payload = buildJsonObject {
                    put("status", "ready")
                    put("ready_agents", readyCount)
                    put("active_sessions", activeCount)
                }
                putResult(payload.toString())
            }

            "agclio_list_agents" -> {
                if (!snapshot.allowReadSessions || bridge == null) return error(-32602, "Tool unavailable")
                if (rejectUnknownKeys(emptySet())) return
                val agents = runCatching { bridge.listAgents() }.getOrElse { return error(-32603, "Failed to list agents") }
                val payload = buildJsonObject {
                    putJsonArray("agents") {
                        agents.forEach { a ->
                            addJsonObject {
                                put("id", a.id)
                                put("name", a.name)
                                put("ready", a.ready)
                                put("status", a.status)
                                put("is_default", a.isDefault)
                            }
                        }
                    }
                }
                putResult(payload.toString())
            }

            "agclio_list_sessions" -> {
                if (!snapshot.allowReadSessions || bridge == null) return error(-32602, "Tool unavailable")
                if (rejectUnknownKeys(setOf("limit"))) return
                val limit = parseOptionalInt(args, "limit", DEFAULT_SESSION_LIMIT, 1, MAX_SESSION_LIMIT)
                    ?: return error(-32602, "Invalid limit")
                val sessions = runCatching { bridge.listSessions(limit) }
                    .getOrElse { return error(-32603, "Failed to list sessions") }
                val payload = buildJsonObject {
                    putJsonArray("sessions") {
                        sessions.forEach { s ->
                            addJsonObject {
                                put("session_id", s.sessionId)
                                put("title", s.title)
                                put("agent", s.agent)
                                put("status", s.status)
                                put("updated_at", s.updatedAt)
                                put("preview", s.preview)
                            }
                        }
                    }
                }
                putResult(payload.toString())
            }

            "agclio_get_session" -> {
                if (!snapshot.allowReadSessions || bridge == null) return error(-32602, "Tool unavailable")
                if (rejectUnknownKeys(setOf("session_id"))) return
                val sessionId = parseRequiredString(args, "session_id")
                    ?: return error(-32602, "Missing or invalid session_id")
                val detail = runCatching { bridge.getSession(sessionId) }
                    .getOrElse { return error(-32603, "Failed to read session") }
                    ?: return error(-32602, "Session not found")
                val payload = buildJsonObject {
                    put("session_id", detail.sessionId)
                    put("title", detail.title)
                    put("agent", detail.agent)
                    put("status", detail.status)
                    put("phase", detail.phase)
                    detail.latestReply?.let { put("latest_reply", it) }
                    detail.pendingPrompt?.let { put("pending_prompt", it) }
                    put("updated_at", detail.updatedAt)
                    detail.error?.let { put("error", it) }
                }
                putResult(payload.toString())
            }

            "agclio_run_agent" -> {
                if (!snapshot.allowDriveAgent || bridge == null) return error(-32602, "Tool unavailable")
                if (rejectUnknownKeys(setOf("prompt", "agent", "session_id", "wait_seconds"))) return
                val prompt = parseRequiredString(args, "prompt")
                    ?: return error(-32602, "Missing or invalid prompt")
                val agent = parseOptionalString(args, "agent")
                    ?: if (args["agent"] != null && args["agent"] !is JsonNull) return error(-32602, "Invalid agent") else null
                val sessionId = parseOptionalString(args, "session_id")
                    ?: if (args["session_id"] != null && args["session_id"] !is JsonNull) return error(-32602, "Invalid session_id") else null
                val waitSeconds = parseOptionalInt(args, "wait_seconds", DEFAULT_WAIT_SECONDS, 0, MAX_WAIT_SECONDS)
                    ?: return error(-32602, "Invalid wait_seconds")
                if (!authorized(ticket, auth)) return error(-32603, "Unauthorized")
                val result = runCatching { bridge.runAgent(prompt, agent, sessionId, waitSeconds) }
                    .getOrElse { return error(-32603, "Agent run failed") }
                val payload = buildJsonObject {
                    put("session_id", result.sessionId)
                    put("agent", result.agent)
                    put("status", result.status)
                    result.reply?.let { put("reply", it) }
                    result.pendingPrompt?.let { put("pending_prompt", it) }
                    result.error?.let { put("error", it) }
                }
                putResult(payload.toString(), isError = result.status == "failed" && result.error != null)
            }

            "agclio_stop_session" -> {
                if (!snapshot.allowDriveAgent || bridge == null) return error(-32602, "Tool unavailable")
                if (rejectUnknownKeys(setOf("session_id"))) return
                val sessionId = parseRequiredString(args, "session_id")
                    ?: return error(-32602, "Missing or invalid session_id")
                if (!authorized(ticket, auth)) return error(-32603, "Unauthorized")
                val result = runCatching { bridge.stopSession(sessionId) }
                    .getOrElse { return error(-32603, "Failed to stop session") }
                val payload = buildJsonObject {
                    put("session_id", result.sessionId)
                    put("stopped", result.stopped)
                    put("message", result.message)
                }
                putResult(payload.toString())
            }

            else -> {
                val chosen = snapshot.checks.firstOrNull { it.tool == toolName }
                if (chosen == null) return error(-32602, "Tool unavailable")
                if (rejectUnknownKeys(emptySet())) return
                if (!authorized(ticket, auth)) return error(-32603, "Unauthorized")
                val checker = permissionChecker ?: return error(-32603, "Check unavailable")
                val allowed = runCatching { checker(chosen) }.getOrNull()
                if (chosen !in current.value.checks) error(-32602, "Tool unavailable")
                else if (allowed == null) error(-32603, "Check unavailable")
                else putResult("${chosen.label}=$allowed")
            }
        }
    }

    private fun parseRequiredString(args: JsonObject, key: String): String? {
        val primitive = args[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun parseOptionalString(args: JsonObject, key: String): String? {
        val el = args[key] ?: return null
        val primitive = el as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun parseOptionalInt(args: JsonObject, key: String, default: Int, min: Int, max: Int): Int? {
        val el = args[key]?.takeUnless { it is JsonNull } ?: return default
        val primitive = el as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val parsed = primitive.intOrNull ?: return null
        return parsed.takeIf { it in min..max }
    }

    private fun JsonArrayBuilder.addTool(
        name: String,
        description: String,
        properties: JsonObjectBuilder.() -> Unit = {},
        required: List<String> = emptyList(),
        readOnlyHint: Boolean = true,
        idempotentHint: Boolean = false,
        openWorldHint: Boolean = false
    ) = addJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties", properties)
            if (required.isNotEmpty()) {
                putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
            }
            put("additionalProperties", false)
        }
        putJsonObject("annotations") {
            put("readOnlyHint", readOnlyHint)
            if (!readOnlyHint) put("destructiveHint", false)
            if (idempotentHint) put("idempotentHint", true)
            if (openWorldHint) put("openWorldHint", true)
        }
    }

    private fun JsonObjectBuilder.putResult(value: String, isError: Boolean = false) = putJsonObject("result") {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", value) } }
        if (isError) put("isError", true)
    }

    private fun respond(client: Socket, code: Int, body: String = "", sessionId: String? = null) {
        val data = body.toByteArray()
        val reason = when (code) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            405 -> "Method Not Allowed"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            if (code == 401) append("WWW-Authenticate: Bearer\r\n")
            if (code == 405) append("Allow: POST, DELETE\r\n")
            if (!sessionId.isNullOrEmpty() && code < 400) append("Mcp-Session-Id: $sessionId\r\n")
            append("Cache-Control: no-store\r\nConnection: close\r\n")
            if (data.isNotEmpty()) append("Content-Type: application/json\r\n")
            append("Content-Length: ${data.size}\r\n\r\n")
        }
        client.getOutputStream().apply {
            write(head.toByteArray())
            if (data.isNotEmpty()) write(data)
            flush()
        }
    }
}
