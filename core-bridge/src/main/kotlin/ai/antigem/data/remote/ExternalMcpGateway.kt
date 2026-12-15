package ai.antigem.data.remote

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

/** One temporary local pairing. No persistent secrets, tasks, terminal or phone APIs. */
object ExternalMcpGateway {
    enum class Check(val tool: String, val label: String, val description: String) {
        ALARM("agclio_check_exact_alarm", "canScheduleExactAlarms", "Check Agclio exact-alarm permission."),
        NOTIFICATIONS("agclio_check_notifications", "notificationsEnabled", "Check Agclio notification permission."),
        BATTERY("agclio_check_battery", "ignoringBatteryOptimizations", "Check Agclio battery optimization exemption.")
    }

    data class State(
        val url: String? = null,
        val starting: Boolean = false,
        val failed: Boolean = false,
        val checks: Set<Check> = emptySet(),
        val connected: Boolean = false
    )

    private val current = MutableStateFlow(State())
    val state = current.asStateFlow()
    private var server: ServerSocket? = null
    private const val PAIRING_MS = 10 * 60 * 1000L
    private var expiresAt = 0L
    private var generation = 0L
    private var authorization = ""
    private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")

    private fun newKey() = "Bearer " + ByteArray(32).also(SecureRandom()::nextBytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun start(checkPermission: (Check) -> Boolean) = startFor(PAIRING_MS, checkPermission)

    @Synchronized
    internal fun startFor(durationMs: Long, checkPermission: (Check) -> Boolean) {
        require(durationMs in 1..PAIRING_MS)
        if (server != null || current.value.starting) return
        val ticket = ++generation
        current.value = State(starting = true)
        thread(name = "Agclio-MCP-pair", isDaemon = true) {
            try {
                // Never share the SSH-forwarded Android automation port.
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { socket ->
                    val host = "127.0.0.1:${socket.localPort}"
                    val key = newKey()
                    val until = System.currentTimeMillis() + durationMs
                    synchronized(this) {
                        if (ticket != generation) return@thread
                        expiresAt = until
                        server = socket
                        authorization = key
                        current.value = State(url = "http://$host/mcp")
                    }
                    while (!socket.isClosed) {
                        val remaining = until - System.currentTimeMillis()
                        if (remaining !in 1..durationMs) {
                            synchronized(this) { if (ticket == generation) stop() }
                            break
                        }
                        socket.soTimeout = remaining.coerceAtMost(30_000).toInt()
                        val accepted = try { socket.accept() } catch (_: SocketTimeoutException) { continue }
                        accepted.use { client ->
                            try {
                                client.soTimeout = 2500
                                handle(client, host, ticket, checkPermission)
                            } catch (_: IOException) {
                                // Timed out or disconnected.
                            } catch (_: RuntimeException) {
                                runCatching { respond(client, 400) }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // No request data, keys or stack traces in logs.
            } finally {
                synchronized(this) {
                    if (ticket == generation) {
                        server = null
                        authorization = ""
                        current.value = State(failed = true)
                    }
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        generation++
        authorization = ""
        runCatching { server?.close() }
        server = null
        current.value = State()
    }

    @Synchronized
    fun allowCheck(check: Check, value: Boolean) {
        if (server == null) return
        val checks = current.value.checks
        current.value = current.value.copy(checks = if (value) checks + check else checks - check)
    }

    @Synchronized
    fun rotate() {
        if (server == null) return
        authorization = newKey()
        current.value = current.value.copy(connected = false, checks = emptySet())
    }

    @Synchronized
    fun authorizationForCopy(): String? = authorization.takeIf { it.isNotEmpty() && System.currentTimeMillis() < expiresAt }

    @Synchronized
    private fun authorized(ticket: Long, presented: String): Boolean =
        ticket == generation && System.currentTimeMillis() < expiresAt && authorization.isNotEmpty() &&
            MessageDigest.isEqual(authorization.toByteArray(), presented.toByteArray())

    // One bounded request per connection. Native clients only, no browser CORS or redirects.
    private fun handle(client: Socket, host: String, ticket: Long, checkPermission: (Check) -> Boolean) {
        val input = client.getInputStream().buffered()
        val start = System.nanoTime()
        var remaining = 8192
        fun withinDeadline() = System.nanoTime() - start < 4_000_000_000L
        fun line(): String = buildString {
            while (true) {
                require(--remaining >= 0 && withinDeadline())
                val b = input.read()
                if (b == 13) {
                    require(input.read() == 10)
                    break
                }
                require(b in 32..126)
                append(b.toChar())
            }
        }
        val request = line().split(' ')
        if (request.size != 3 || request[1] != "/mcp" || request[2] != "HTTP/1.1") return respond(client, 400)
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            val key = header.substringBefore(':').lowercase()
            require(':' in header && key.matches(Regex("[a-z0-9-]+")) && key !in headers)
            headers[key] = header.substringAfter(':').trim()
        }
        if (headers["host"] != host || "origin" in headers) return respond(client, 403)
        val auth = headers["authorization"].orEmpty()
        if (!authorized(ticket, auth)) return respond(client, 401)
        if (request[0] != "POST") return respond(client, 405)
        if ("transfer-encoding" in headers || "content-encoding" in headers) return respond(client, 400)
        if (!headers["content-type"].orEmpty().substringBefore(';').trim().equals("application/json", true)) {
            return respond(client, 415)
        }
        if (headers["mcp-protocol-version"]?.let { it !in versions } == true) return respond(client, 400)
        val size = headers["content-length"]?.toIntOrNull() ?: return respond(client, 411)
        if (size !in 1..16384) return respond(client, 413)
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            require(withinDeadline())
            val read = input.read(bytes, offset, size - offset)
            require(read > 0)
            offset += read
        }
        val body = bytes.decodeToString(throwOnInvalidSequence = true)
        require(body.count { it == '[' || it == '{' } <= 128)
        val req = Json.parseToJsonElement(body) as? JsonObject ?: return respond(client, 400)
        if (!authorized(ticket, auth)) return respond(client, 401)
        if (req["jsonrpc"] != JsonPrimitive("2.0")) return respond(client, 400)
        val method = (req["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = req["id"]
        if (id == null && method?.startsWith("notifications/") == true) return respond(client, 202)
        if (id !is JsonPrimitive || (!id.isString && id.longOrNull == null)) return respond(client, 400)
        val params = req["params"] as? JsonObject
        val response = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            fun error(code: Int, message: String) = putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
            when (method) {
                "initialize" -> {
                    val version = (params?.get("protocolVersion") as? JsonPrimitive)?.content
                    if (version == null) error(-32602, "Missing protocolVersion")
                    else {
                        putJsonObject("result") {
                            put("protocolVersion", versions.firstOrNull { it == version } ?: versions.first())
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                            putJsonObject("serverInfo") { put("name", "Agclio"); put("version", "1.0") }
                        }
                        synchronized(this@ExternalMcpGateway) {
                            if (authorized(ticket, auth)) current.value = current.value.copy(connected = true)
                        }
                    }
                }
                "ping" -> putJsonObject("result") {}
                "tools/list" -> putJsonObject("result") {
                    putJsonArray("tools") {
                        addTool("agclio_status", "Check whether this local MCP connection is active.")
                        current.value.checks.forEach { addTool(it.tool, it.description) }
                    }
                }
                "tools/call" -> {
                    val args = params?.get("arguments")
                    val name = params?.get("name")
                    val chosen = current.value.checks.firstOrNull { JsonPrimitive(it.tool) == name }
                    when {
                        args != null && args != JsonObject(emptyMap()) -> error(-32602, "No arguments allowed")
                        name == JsonPrimitive("agclio_status") -> putResult("ready")
                        chosen != null && authorized(ticket, auth) -> {
                            val allowed = runCatching { checkPermission(chosen) }.getOrNull()
                            if (chosen !in current.value.checks) error(-32602, "Tool unavailable")
                            else if (allowed == null) error(-32603, "Check unavailable")
                            else putResult("${chosen.label}=$allowed")
                        }
                        else -> error(-32602, "Tool unavailable")
                    }
                }
                else -> error(-32601, "Method not found")
            }
        }
        if (!authorized(ticket, auth)) return respond(client, 401)
        respond(client, 200, response.toString())
    }

    private fun JsonArrayBuilder.addTool(name: String, description: String) = addJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {}
            put("additionalProperties", false)
        }
        putJsonObject("annotations") { put("readOnlyHint", true) }
    }

    private fun JsonObjectBuilder.putResult(value: String) = putJsonObject("result") {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", value) } }
    }

    private fun respond(client: Socket, code: Int, body: String = "") {
        val data = body.toByteArray()
        val head = buildString {
            append("HTTP/1.1 $code ").append(if (code < 300) "OK" else "Error").append("\r\n")
            if (code == 401) append("WWW-Authenticate: Bearer\r\n")
            if (code == 405) append("Allow: POST\r\n")
            append("Cache-Control: no-store\r\nConnection: close\r\n")
            if (data.isNotEmpty()) append("Content-Type: application/json\r\n")
            append("Content-Length: ${data.size}\r\n\r\n")
        }
        client.getOutputStream().apply { write(head.toByteArray()); write(data); flush() }
    }
}
