package com.agclio.data.remote

import android.content.Context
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
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*

/**
 * Local & opt-in LAN MCP Streamable HTTP server for external clients.
 * Defaults strictly to loopback (127.0.0.1); LAN access binds 0.0.0.0 with private-CIDR/VPN
 * filtering, constant-time Bearer token auth, Origin rejection, per-IP 429 rate limiting,
 * notification-based runtime approval for sensitive tools, and a 200-entry audit ring buffer.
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
        val lanUrls: List<String> = emptyList(),
        val port: Int? = null,
        val starting: Boolean = false,
        val failed: Boolean = false,
        val allowLanAccess: Boolean = false,
        val checks: Set<Check> = emptySet(),
        val allowReadSessions: Boolean = true,
        val allowDriveAgent: Boolean = false,
        val allowPhoneRead: Boolean = false,
        val allowPhoneAct: Boolean = false,
        val allowAppFunctions: Boolean = false,
        val connected: Boolean = false,
        val auditCount: Int = 0
    )

    private val current = MutableStateFlow(State())
    val state = current.asStateFlow()

    private val rateLimiter = ExternalMcpAccess.AuthRateLimiter()
    private val auditLog = ExternalMcpAuditLog()
    private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")

    private var server: ServerSocket? = null
    private var workers: ExecutorService? = null
    private var generation = 0L
    private var authorization = ""
    private var mcpSessionId = ""

    @Volatile private var appContext: Context? = null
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
        appContext = context.applicationContext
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
        appContext = null
        this.store = store
        this.agentBridge = agentBridge
        this.permissionChecker = checkPermission
        rateLimiter.clear()
        auditLog.clear()
        ExternalMcpApproval.reset(null)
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
        val lanEnabled = store.allowLanAccess
        current.value = current.value.copy(
            starting = true,
            failed = false,
            allowLanAccess = lanEnabled,
            checks = store.allowedChecks,
            allowReadSessions = store.allowReadSessions,
            allowDriveAgent = store.allowDriveAgent,
            allowPhoneRead = store.allowPhoneRead,
            allowPhoneAct = store.allowPhoneAct,
            allowAppFunctions = store.allowAppFunctions
        )
        val workerSeq = AtomicInteger(1)
        // Existing four workers are a bound on active connections, not an unbounded
        // backlog of unauthenticated accepted sockets.
        val pool = ThreadPoolExecutor(MAX_WORKERS, MAX_WORKERS, 0L, TimeUnit.MILLISECONDS, SynchronousQueue()) { runnable ->
            Thread(runnable, "Agclio-MCP-worker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        workers = pool

        thread(name = "Agclio-MCP-accept", isDaemon = true) {
            try {
                openSocket(requestedPort, lanEnabled).use { socket ->
                    val boundPort = socket.localPort
                    // The actual listener is IPv4-only: never advertise unusable IPv6 URLs.
                    val lanIps = if (lanEnabled) ExternalMcpAccess.enumerateLanAddresses().filter { ':' !in it } else emptyList()
                    val lanUrls = lanIps.map { ExternalMcpAccess.formatUrl(it, boundPort) }
                    val key = synchronized(this) {
                        if (ticket != generation) return@thread
                        val persisted = store.token.takeIf { it.startsWith("Bearer ") && it.length >= 39 }
                        val resolved = persisted ?: newKey().also { store.token = it }
                        server = socket
                        authorization = resolved
                        mcpSessionId = UUID.randomUUID().toString()
                        current.value = current.value.copy(
                            url = "http://127.0.0.1:$boundPort/mcp",
                            lanUrls = lanUrls,
                            port = boundPort,
                            starting = false,
                            failed = false,
                            allowLanAccess = lanEnabled,
                            checks = store.allowedChecks,
                            allowReadSessions = store.allowReadSessions,
                            allowDriveAgent = store.allowDriveAgent,
                            allowPhoneRead = store.allowPhoneRead,
                            allowPhoneAct = store.allowPhoneAct,
                            allowAppFunctions = store.allowAppFunctions
                        )
                        resolved
                    }
                    synchronized(this) {
                        if (ticket == generation && server === socket && lanEnabled) appContext?.let { ExternalMcpExtensions.hostServiceController?.invoke(it, true) }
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
                                        handle(client, boundPort, ticket, lanEnabled)
                                    } catch (_: IOException) {
                                        // Timed out or disconnected.
                                    } catch (_: RuntimeException) {
                                        runCatching { ExternalMcpExtensions.respond(client, 400) }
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
                            lanUrls = emptyList(),
                            port = null,
                            starting = false,
                            failed = true,
                            connected = false
                        )
                        if (lanEnabled) appContext?.let { ExternalMcpExtensions.hostServiceController?.invoke(it, false) }
                    }
                }
            }
        }
    }

    private fun openSocket(preferredPort: Int, lanEnabled: Boolean): ServerSocket {
        val bindAddr = InetAddress.getByName(if (lanEnabled) "0.0.0.0" else "127.0.0.1")
        if (preferredPort in 1024..65535) {
            runCatching {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddr, preferredPort), 16)
                }
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddr, 0), 16)
        }
    }

    @Synchronized
    fun stop(persistDisabled: Boolean = true) {
        generation++
        if (persistDisabled) store.enabled = false
        authorization = ""
        mcpSessionId = ""
        ExternalMcpApproval.reset(appContext)
        runCatching { server?.close() }
        server = null
        runCatching { workers?.shutdownNow() }
        workers = null
        appContext?.let { ExternalMcpExtensions.hostServiceController?.invoke(it, false) }
        current.value = State(
            allowLanAccess = store.allowLanAccess,
            checks = store.allowedChecks,
            allowReadSessions = store.allowReadSessions,
            allowDriveAgent = store.allowDriveAgent,
            allowPhoneRead = store.allowPhoneRead,
            allowPhoneAct = store.allowPhoneAct,
            allowAppFunctions = store.allowAppFunctions,
            auditCount = auditLog.snapshot().size
        )
    }

    @Synchronized
    fun setAllowLanAccess(value: Boolean) {
        val changed = store.allowLanAccess != value
        store.allowLanAccess = value
        current.value = current.value.copy(allowLanAccess = value)
        if (changed && (server != null || current.value.starting)) {
            val port = store.port
            stop(persistDisabled = false)
            start(preferredPort = port, persistEnabled = false)
        }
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
        if (!value) ExternalMcpApproval.revokeTier(ExternalMcpTier.AGENT_DRIVE, appContext)
    }

    @Synchronized
    fun setAllowPhoneRead(value: Boolean) {
        store.allowPhoneRead = value
        current.value = current.value.copy(allowPhoneRead = value)
        if (!value) ExternalMcpApproval.revokeTier(ExternalMcpTier.PHONE_READ, appContext)
    }

    @Synchronized
    fun setAllowPhoneAct(value: Boolean) {
        store.allowPhoneAct = value
        current.value = current.value.copy(allowPhoneAct = value)
        if (!value) ExternalMcpApproval.revokeTier(ExternalMcpTier.PHONE_ACT, appContext)
    }

    @Synchronized
    fun setAllowAppFunctions(value: Boolean) {
        store.allowAppFunctions = value
        current.value = current.value.copy(allowAppFunctions = value)
        if (!value) ExternalMcpApproval.revokeTier(ExternalMcpTier.APP_FUNCTIONS, appContext)
    }

    @Synchronized
    fun rotate() {
        val fresh = newKey()
        store.token = fresh
        ExternalMcpApproval.reset(appContext)
        rateLimiter.clear()
        if (server != null) {
            authorization = fresh
            mcpSessionId = UUID.randomUUID().toString()
            current.value = current.value.copy(connected = false)
        }
    }

    @Synchronized
    fun authorizationForCopy(): String? = authorization.takeIf { it.isNotEmpty() && server != null }

    @Synchronized
    fun configSnippetForCopy(): String? {
        val auth = authorizationForCopy() ?: return null
        val targetUrl = current.value.lanUrls.firstOrNull() ?: current.value.url ?: return null
        return ExternalMcpExtensions.buildConfigSnippet(targetUrl, auth)
    }

    fun auditEntries(): List<ExternalMcpAuditEntry> = auditLog.snapshot()

    fun clearAuditLog() {
        auditLog.clear()
        current.update { it.copy(auditCount = 0) }
    }

    private fun recordAudit(
        remoteIp: String,
        tool: String,
        tier: ExternalMcpTier,
        decision: ExternalMcpDecision,
        durationMs: Long,
        summary: String = ""
    ) {
        auditLog.record(
            ExternalMcpAuditEntry(
                timestampMs = System.currentTimeMillis(),
                remoteIp = remoteIp,
                tool = tool,
                tier = tier,
                decision = decision,
                durationMs = durationMs.coerceAtLeast(0L),
                summary = summary
            )
        )
        current.update { it.copy(auditCount = auditLog.snapshot().size) }
    }

    @Synchronized
    private fun syncStateFromStore() {
        current.value = current.value.copy(
            allowLanAccess = store.allowLanAccess,
            checks = store.allowedChecks,
            allowReadSessions = store.allowReadSessions,
            allowDriveAgent = store.allowDriveAgent,
            allowPhoneRead = store.allowPhoneRead,
            allowPhoneAct = store.allowPhoneAct,
            allowAppFunctions = store.allowAppFunctions,
            auditCount = auditLog.snapshot().size
        )
    }

    @Synchronized
    private fun authorized(ticket: Long, presented: String): Boolean =
        ticket == generation && authorization.isNotEmpty() &&
            MessageDigest.isEqual(authorization.toByteArray(), presented.toByteArray())

    // One bounded request per connection. Native/LAN clients only, no browser CORS or redirects.
    private fun handle(
        client: Socket,
        boundPort: Int,
        ticket: Long,
        lanEnabled: Boolean
    ) {
        val remoteAddr = client.inetAddress
        val remoteIp = remoteAddr?.hostAddress?.substringBefore('%') ?: "unknown"
        val isLoopbackClient = remoteAddr?.isLoopbackAddress == true
        if (!isLoopbackClient && (!lanEnabled || remoteAddr == null || !ExternalMcpAccess.isPrivateOrLanAddress(remoteAddr))) {
            return ExternalMcpExtensions.respond(client, 403)
        }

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
            return ExternalMcpExtensions.respond(client, 400)
        }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = readLine()
            if (header.isEmpty()) break
            val key = header.substringBefore(':').lowercase()
            require(':' in header && key.matches(Regex("[a-z0-9-]+")) && key !in headers)
            headers[key] = header.substringAfter(':').trim()
        }

        val hostHeader = headers["host"].orEmpty()
        val localAddress = setOfNotNull(client.localAddress?.hostAddress?.substringBefore('%'))
        if (!ExternalMcpAccess.isValidHostHeader(hostHeader, boundPort, lanEnabled, localAddress) || "origin" in headers) {
            return ExternalMcpExtensions.respond(client, 403)
        }

        rateLimiter.retryAfterSeconds(remoteIp)?.let { retryAfter ->
            recordAudit(remoteIp, "auth", ExternalMcpTier.READ_ONLY, ExternalMcpDecision.RATE_LIMITED, 0L)
            return ExternalMcpExtensions.respond(client, 429, retryAfterSeconds = retryAfter)
        }

        val auth = headers["authorization"].orEmpty()
        if (!authorized(ticket, auth)) {
            rateLimiter.recordFailure(remoteIp)
            return ExternalMcpExtensions.respond(client, 401)
        }

        val method = request[0]
        if (method == "DELETE") return ExternalMcpExtensions.respond(client, 204, sessionId = mcpSessionId)
        if (method != "POST") return ExternalMcpExtensions.respond(client, 405)

        if ("content-encoding" in headers) return ExternalMcpExtensions.respond(client, 400)
        if (!headers["content-type"].orEmpty().substringBefore(';').trim().equals("application/json", true)) {
            return ExternalMcpExtensions.respond(client, 415)
        }
        if (headers["mcp-protocol-version"]?.let { it !in versions } == true) return ExternalMcpExtensions.respond(client, 400)
        val clientSessionId = headers["mcp-session-id"]
        if (clientSessionId != null && (clientSessionId.isEmpty() || clientSessionId.length > 128)) {
            return ExternalMcpExtensions.respond(client, 400)
        }

        val bodyBytes = when (val te = headers["transfer-encoding"]) {
            null -> {
                val size = headers["content-length"]?.toIntOrNull() ?: return ExternalMcpExtensions.respond(client, 411)
                if (size !in 1..MAX_BODY_BYTES) return ExternalMcpExtensions.respond(client, 413)
                ExternalMcpExtensions.readExact(input, size, ::withinReadDeadline)
            }
            else -> {
                if ("content-length" in headers) return ExternalMcpExtensions.respond(client, 400)
                if (!te.equals("chunked", ignoreCase = true)) return ExternalMcpExtensions.respond(client, 400)
                ExternalMcpExtensions.readChunkedBody(input, MAX_BODY_BYTES, ::readLine, ::withinReadDeadline) ?: return ExternalMcpExtensions.respond(client, 413)
            }
        }
        if (bodyBytes.isEmpty()) return ExternalMcpExtensions.respond(client, 400)

        val body = bodyBytes.decodeToString(throwOnInvalidSequence = true)
        require(body.count { it == '[' || it == '{' } <= MAX_JSON_NESTING_TOKENS)
        val req = Json.parseToJsonElement(body) as? JsonObject ?: return ExternalMcpExtensions.respond(client, 400)
        if (!authorized(ticket, auth)) return ExternalMcpExtensions.respond(client, 401)
        if (req["jsonrpc"] != JsonPrimitive("2.0")) return ExternalMcpExtensions.respond(client, 400)

        val rpcMethod = (req["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = req["id"]
        if (id == null && rpcMethod?.startsWith("notifications/") == true) {
            return ExternalMcpExtensions.respond(client, 202, sessionId = mcpSessionId)
        }
        if (id !is JsonPrimitive || (!id.isString && id.longOrNull == null)) return ExternalMcpExtensions.respond(client, 400)
        val params = req["params"] as? JsonObject

        val response = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            fun error(code: Int, message: String) {
                putJsonObject("error") { put("code", code); put("message", message) }
            }
            when (rpcMethod) {
                "initialize" -> {
                    val version = (params?.get("protocolVersion") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (version == null) error(-32602, "Missing protocolVersion")
                    else {
                        putJsonObject("result") {
                            put("protocolVersion", versions.firstOrNull { it == version } ?: versions.first())
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                            putJsonObject("serverInfo") { put("name", "Agclio"); put("version", "2.1") }
                        }
                        synchronized(this@ExternalMcpGateway) {
                            if (authorized(ticket, auth)) current.value = current.value.copy(connected = true)
                        }
                    }
                }
                "ping" -> putJsonObject("result") {}
                "tools/list" -> putJsonObject("result") { putJsonArray("tools") { ExternalMcpExtensions.appendBuiltInTools(this, current.value, agentBridge != null, MAX_SESSION_LIMIT, MAX_WAIT_SECONDS) } }
                "tools/call" -> handleToolCall(params, ticket, auth, id, remoteIp, !isLoopbackClient, ::error)
                else -> error(-32601, "Method not found")
            }
        }
        if (!authorized(ticket, auth)) return ExternalMcpExtensions.respond(client, 401)
        ExternalMcpExtensions.respond(client, 200, response.toString(), sessionId = mcpSessionId)
    }

    private fun JsonObjectBuilder.handleToolCall(
        params: JsonObject?,
        ticket: Long,
        auth: String,
        rpcId: JsonElement,
        remoteIp: String,
        isRemoteLan: Boolean,
        error: (Int, String) -> Unit
    ) {
        val toolName = (params?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return error(-32602, "Missing tool name")
        val args = when (val rawArgs = params["arguments"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> rawArgs
            else -> return error(-32602, "arguments must be an object")
        }

        val callStartMs = System.currentTimeMillis()
        val tier = ExternalMcpPolicy.classifyTool(toolName)

        fun rejectUnknownKeys(allowed: Set<String>): Boolean {
            if (args.keys.any { it !in allowed }) {
                error(-32602, "Unsupported argument")
                return true
            }
            return false
        }

        fun checkApproval(admitted: () -> Boolean): Boolean {
            if (!admitted()) {
                error(-32603, "Tool authorization changed")
                return false
            }
            if (!ExternalMcpPolicy.requiresRuntimeApproval(tier, isRemoteLan)) return true
            val decision = ExternalMcpApproval.requestApproval(appContext, toolName, tier, remoteIp, admitted = admitted)
            if (decision == ExternalMcpDecision.ALLOWED) {
                if (admitted()) return true
                error(-32603, "Tool authorization changed")
                return false
            }
            recordAudit(remoteIp, toolName, tier, decision, System.currentTimeMillis() - callStartMs)
            val msg = if (decision == ExternalMcpDecision.TIMEOUT) "Approval timed out" else "Approval denied by user"
            error(-32001, msg)
            return false
        }

        val snapshot = current.value
        val bridge = agentBridge

        fun forward(operation: String, payload: JsonObject, drive: Boolean = false) {
            fun allowed() = authorized(ticket, auth) &&
                (if (drive) current.value.allowDriveAgent else current.value.allowReadSessions)
            if (bridge == null || !allowed()) return error(-32602, "Tool unavailable")
            if (!checkApproval(::allowed)) return
            val result = runCatching { bridge.call(operation, payload, ::allowed) }
                .getOrElse {
                    recordAudit(remoteIp, toolName, tier, ExternalMcpDecision.ERROR, System.currentTimeMillis() - callStartMs)
                    if (!allowed()) return error(-32603, "Tool authorization changed")
                    if (operation == "run_agent") {
                        putResult(buildJsonObject {
                            put("status", "unknown")
                            put("request_id", payload["request_id"] ?: JsonNull)
                            put("error", "Native receipt was not confirmed; query request_id before retrying.")
                        }.toString())
                        return
                    }
                    return error(-32603, "Local Agent request not confirmed")
                }
            if (!allowed()) return error(-32603, "Tool authorization changed")
            val isErr = result["status"]?.jsonPrimitive?.content == "failed"
            recordAudit(
                remoteIp, toolName, tier,
                if (isErr) ExternalMcpDecision.ERROR else ExternalMcpDecision.ALLOWED,
                System.currentTimeMillis() - callStartMs
            )
            putResult(result.toString(), isError = isErr)
        }

        fun validOptionalStrings(vararg keys: String) = keys.all { key ->
            args[key] == null || args[key] is JsonNull || parseOptionalString(args, key) != null
        }

        when (toolName) {
            "agclio_status" -> {
                if (rejectUnknownKeys(emptySet())) return
                if (!snapshot.allowReadSessions || bridge == null) {
                    recordAudit(remoteIp, toolName, tier, ExternalMcpDecision.ALLOWED, System.currentTimeMillis() - callStartMs)
                    putResult(buildJsonObject { put("status", "ready") }.toString())
                } else forward("status", args)
            }
            "agclio_list_agents" -> {
                if (rejectUnknownKeys(emptySet())) return
                forward("list_agents", args)
            }
            "agclio_list_sessions" -> {
                if (rejectUnknownKeys(setOf("limit"))) return
                val limit = parseOptionalInt(args, "limit", DEFAULT_SESSION_LIMIT, 1, MAX_SESSION_LIMIT)
                    ?: return error(-32602, "Invalid limit")
                forward("list_sessions", JsonObject(args + ("limit" to JsonPrimitive(limit))))
            }
            "agclio_get_session" -> {
                if (rejectUnknownKeys(setOf("session_id", "agent", "request_id"))) return
                if (!validOptionalStrings("session_id", "agent", "request_id") ||
                    (parseOptionalString(args, "session_id") == null && parseOptionalString(args, "request_id") == null))
                    return error(-32602, "Missing or invalid session_id/request_id")
                forward("get_session", args)
            }
            "agclio_run_agent" -> {
                if (rejectUnknownKeys(setOf("prompt", "agent", "session_id", "wait_seconds", "request_id", "target"))) return
                val prompt = parseRequiredString(args, "prompt") ?: return error(-32602, "Missing or invalid prompt")
                if (!validOptionalStrings("agent", "session_id", "request_id", "target"))
                    return error(-32602, "Invalid agent/session/request/target")
                val wait = parseOptionalInt(args, "wait_seconds", DEFAULT_WAIT_SECONDS, 0, MAX_WAIT_SECONDS)
                    ?: return error(-32602, "Invalid wait_seconds")
                val requestId = parseOptionalString(args, "request_id") ?: UUID.nameUUIDFromBytes(
                    (mcpSessionId + ":" + rpcId.toString() + ":" +
                        JsonObject(args.toSortedMap().filterKeys { it != "wait_seconds" }).toString()).toByteArray(Charsets.UTF_8)
                ).toString()
                forward("run_agent", JsonObject(args + mapOf(
                    "prompt" to JsonPrimitive(prompt),
                    "wait_seconds" to JsonPrimitive(wait),
                    "request_id" to JsonPrimitive(requestId)
                )), drive = true)
            }
            "agclio_stop_session" -> {
                if (rejectUnknownKeys(setOf("session_id", "agent", "turn_id"))) return
                if (parseRequiredString(args, "session_id") == null || !validOptionalStrings("agent", "turn_id"))
                    return error(-32602, "Missing or invalid session/agent/turn")
                forward("stop_session", args, drive = true)
            }
            else -> {
                val chosen = snapshot.checks.firstOrNull { it.tool == toolName }
                if (chosen != null) {
                    if (rejectUnknownKeys(emptySet())) return
                    if (!authorized(ticket, auth)) return error(-32603, "Unauthorized")
                    val checker = permissionChecker ?: return error(-32603, "Check unavailable")
                    val allowed = runCatching { checker(chosen) }.getOrNull()
                    if (chosen !in current.value.checks) error(-32602, "Tool unavailable")
                    else if (allowed == null) error(-32603, "Check unavailable")
                    else {
                        recordAudit(remoteIp, toolName, tier, ExternalMcpDecision.ALLOWED, System.currentTimeMillis() - callStartMs)
                        putResult("${chosen.label}=$allowed")
                    }
                    return
                }
                if (ExternalMcpExtensions.isExtendedToolEnabled(toolName, snapshot)) {
                    val ctx = appContext ?: return error(-32603, "Android context unavailable")
                    fun allowed() = authorized(ticket, auth) && ExternalMcpExtensions.isExtendedToolEnabled(toolName, current.value)
                    if (!checkApproval(::allowed)) return
                    val outcome = runCatching { ExternalMcpExtensions.callExtendedTool(ctx, toolName, args, ::allowed) }
                    val result = outcome.getOrElse {
                        recordAudit(remoteIp, toolName, tier, ExternalMcpDecision.ERROR, System.currentTimeMillis() - callStartMs)
                        return error(-32603, "Tool execution not confirmed; do not replay.")
                    }
                    if (!allowed()) {
                        recordAudit(remoteIp, toolName, tier, ExternalMcpDecision.DENIED, System.currentTimeMillis() - callStartMs)
                        return error(-32603, "Tool authorization changed; outcome unconfirmed. Do not replay.")
                    }
                    val isErr = result["isError"] == JsonPrimitive(true)
                    recordAudit(
                        remoteIp, toolName, tier,
                        if (isErr) ExternalMcpDecision.ERROR else ExternalMcpDecision.ALLOWED,
                        System.currentTimeMillis() - callStartMs
                    )
                    put("result", result)
                    return
                }
                error(-32602, "Tool unavailable")
            }
        }
    }

    private fun parseRequiredString(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseOptionalString(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseOptionalInt(args: JsonObject, key: String, default: Int, min: Int, max: Int): Int? {
        val el = args[key]?.takeUnless { it is JsonNull } ?: return default
        val primitive = el as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.intOrNull?.takeIf { it in min..max }
    }

    private fun JsonObjectBuilder.putResult(value: String, isError: Boolean = false) = putJsonObject("result") {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", value) } }
        if (isError) put("isError", true)
    }

}
