package ai.antigem.data.remote

import android.content.Context
import android.util.Log
import ai.antigem.data.local.LocalTerminalBridge
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embedded Local Bridge Server providing JSON-RPC 2.0 MCP and REST APIs
 * for Live Terminal Control, Android Automation and Theme MCP endpoints.
 */
class AndroidLocalBridgeServer private constructor() {

    enum class McpEndpoint(val serverName: String) {
        TERMINAL("terminal_mcp"),
        ANDROID(AndroidAutomationMcpPreset.SERVER),
        THEME("theme_mcp"),
        WEB_PREVIEW(ai.antigem.data.webpreview.WebPreviewMcp.SERVER_NAME),
    }

    companion object {
        const val THEME_MCP_NAME = "theme_mcp"
        const val WEB_PREVIEW_MCP_NAME = ai.antigem.data.webpreview.WebPreviewMcp.SERVER_NAME
        private const val TAG = "AndroidBridgeServer"
        private const val MAX_HEADER_BYTES = 64 * 1024
        /** All bridge routes decode JSON/UTF-8 text in memory; cap at 16 MiB to prevent OOM. */
        private const val MAX_JSON_BODY_BYTES = 16L * 1024 * 1024
        private const val CLIENT_POOL_CORE_SIZE = 2
        private const val CLIENT_POOL_MAX_SIZE = 16
        private const val CLIENT_POOL_KEEP_ALIVE_SECONDS = 60L
        private const val CLIENT_POOL_QUEUE_CAPACITY = 64
        /** Differs from the old com.termux build's port so both apps can run together. */
        val DEFAULT_PORT = ai.antigem.data.preferences.AppBuildConfig.browserMcpPort
        val instance: AndroidLocalBridgeServer by lazy { AndroidLocalBridgeServer() }
    }

    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var clientThreadPool: ThreadPoolExecutor? = null
    private var appContext: Context? = null
    @Volatile
    private var cachedDeviceId: String = ""
    @Volatile
    var boundPort: Int = DEFAULT_PORT
        private set

    @Synchronized
    fun listeningPort(): Int? = serverSocket?.takeIf { it.isBound && !it.isClosed }?.localPort

    /** A connection preset, not a live permission grant. Never write a guessed Android port. */
    @Synchronized
    fun androidAutomationPreset(): AndroidAutomationMcpPreset? =
        if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) null
        else AndroidAutomationMcpPreset.forListener(listeningPort(), cachedDeviceId)

    @Synchronized
    fun start(context: Context, port: Int = DEFAULT_PORT) {
        if (serverJob?.isActive == true) return
        appContext = context.applicationContext
        cachedDeviceId = try {
            android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: ""
        } catch (_: Exception) { "" }
        LocalTerminalBridge.instance.init(context)
        CustomSlashCommands.init(context)

        val pool = clientThreadPool?.takeUnless { it.isShutdown || it.isTerminated }
            ?: createClientThreadPool().also { clientThreadPool = it }

        val job = serverScope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            var listener: ServerSocket? = null
            try {
                val socket = synchronized(this@AndroidLocalBridgeServer) {
                    if (serverJob !== owner) return@launch
                    val bindAddr = InetAddress.getByName("127.0.0.1")
                    var currentPort = port
                    var candidate: ServerSocket? = null
                    for (attempt in 0..5) {
                        try {
                            candidate = ServerSocket(currentPort, 50, bindAddr)
                            break
                        } catch (_: Exception) {
                            currentPort++
                        }
                    }
                    (candidate ?: ServerSocket(0, 50, bindAddr)).also {
                        listener = it
                        serverSocket = it
                        boundPort = it.localPort
                    }
                }
                Log.i(TAG, "Bridge MCP / REST Server running on http://127.0.0.1:$boundPort")
                // A remote server reaches this MCP server through an SSH reverse tunnel.
                RemoteServerManager.resyncTunnels()

                while (isActive && !socket.isClosed) {
                    val client = socket.accept()
                    try {
                        pool.execute {
                            handleClient(client)
                        }
                    } catch (e: RejectedExecutionException) {
                        Log.w(TAG, "Client connection rejected (pool saturated or shutting down)", e)
                        if (!pool.isShutdown) {
                            runCatching {
                                client.soTimeout = 1000
                                sendResponse(
                                    client.getOutputStream(),
                                    503,
                                    "application/json",
                                    "{\"error\": \"Server busy\"}"
                                )
                            }
                        }
                        runCatching { client.close() }
                    }
                }
            } catch (e: Exception) {
                if (isActive) Log.e(TAG, "Server accept error", e)
            } finally {
                runCatching { listener?.close() }
                synchronized(this@AndroidLocalBridgeServer) {
                    if (serverJob === owner) {
                        serverSocket = null
                        serverJob = null
                        if (clientThreadPool === pool) {
                            pool.shutdownNow()
                            clientThreadPool = null
                        }
                    }
                }
            }
        }
        serverJob = job
        job.start()
    }

    private fun createClientThreadPool(): ThreadPoolExecutor {
        val threadCounter = AtomicInteger(1)
        return ThreadPoolExecutor(
            CLIENT_POOL_CORE_SIZE,
            CLIENT_POOL_MAX_SIZE,
            CLIENT_POOL_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(CLIENT_POOL_QUEUE_CAPACITY),
            ThreadFactory { runnable ->
                Thread(runnable, "AndroidBridgeClient-${threadCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy()
        ).apply {
            allowCoreThreadTimeOut(true)
        }
    }

    @Synchronized
    fun stop() {
        serverJob?.cancel()
        serverJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        clientThreadPool?.shutdownNow()
        clientThreadPool = null
        Log.i(TAG, "Bridge Server stopped")
    }

    /** One HTTP/1.1 request; [body] is the raw body bytes decoded as UTF-8. */
    private class HttpRequest(val method: String, val rawPath: String, val headers: Map<String, String>, val body: String)

    /** Protocol-level client error mapped directly to an HTTP status response. */
    private class HttpProtocolException(val statusCode: Int, message: String) : java.io.IOException(message)

    /** Remembers whether anything was written, so a failure after a response never writes a second one. */
    private class TrackingOutputStream(private val out: OutputStream) : OutputStream() {
        @Volatile var used = false
            private set
        override fun write(b: Int) { used = true; out.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { used = true; out.write(b, off, len) }
        override fun flush() = out.flush()
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val head = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return null
            head.write(b)
            if (head.size() > MAX_HEADER_BYTES) throw HttpProtocolException(431, "Request headers too large")
            val bytes = head.size()
            if (b == '\n'.code) {
                val arr = head.toByteArray()
                val endsCrlf = bytes >= 4 && arr[bytes - 2] == '\r'.code.toByte() && arr[bytes - 3] == '\n'.code.toByte() && arr[bytes - 4] == '\r'.code.toByte()
                val endsLf = bytes >= 2 && arr[bytes - 2] == '\n'.code.toByte()
                if (endsCrlf || endsLf) break
                if (bytes <= 2 && arr.all { it == '\r'.code.toByte() || it == '\n'.code.toByte() }) head.reset()
            }
        }
        val lines = String(head.toByteArray(), Charsets.UTF_8).split('\n').map { it.trimEnd('\r') }
        val requestLine = lines.firstOrNull()?.split(" ")?.takeIf { it.size >= 2 } ?: return null
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val bodyBytes = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> readChunked(input)
            else -> {
                val contentLengthHeader = headers["content-length"]
                val length = if (contentLengthHeader == null) {
                    0L
                } else {
                    val parsed = contentLengthHeader.toLongOrNull()
                    if (parsed == null || parsed < 0L) {
                        throw HttpProtocolException(400, "Invalid Content-Length: $contentLengthHeader")
                    }
                    parsed
                }
                if (length > MAX_JSON_BODY_BYTES) {
                    throw HttpProtocolException(413, "Request body too large ($length bytes; max $MAX_JSON_BODY_BYTES bytes)")
                }
                readExactly(input, length.toInt())
            }
        }
        return HttpRequest(requestLine[0].uppercase(), requestLine[1], headers, String(bodyBytes, Charsets.UTF_8))
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        if (length < 0) throw HttpProtocolException(400, "Invalid Content-Length: $length")
        if (length == 0) return ByteArray(0)
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val r = input.read(buf, read, length - read)
            if (r == -1) throw java.io.EOFException("request body ended after $read of $length bytes")
            read += r
        }
        return buf
    }

    private fun readAsciiLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) break
            if (b != '\r'.code) line.write(b)
            if (line.size() > MAX_HEADER_BYTES) throw HttpProtocolException(400, "Chunk header too large")
        }
        return line.toString(Charsets.US_ASCII.name())
    }

    private fun readChunked(input: InputStream): ByteArray {
        val body = ByteArrayOutputStream()
        while (true) {
            val size = readAsciiLine(input).substringBefore(';').trim().toLongOrNull(16)
                ?: throw HttpProtocolException(400, "Invalid chunk size")
            if (size < 0L) throw HttpProtocolException(400, "Invalid chunk size")
            if (size == 0L) {
                while (readAsciiLine(input).isNotEmpty()) Unit
                break
            }
            if (size > MAX_JSON_BODY_BYTES || body.size().toLong() + size > MAX_JSON_BODY_BYTES) {
                throw HttpProtocolException(413, "Request body too large (max $MAX_JSON_BODY_BYTES bytes)")
            }
            body.write(readExactly(input, size.toInt()))
            readAsciiLine(input)
        }
        return body.toByteArray()
    }

    private fun handleClient(socket: Socket) {
        var request: HttpRequest? = null
        var output: TrackingOutputStream? = null
        try {
            socket.soTimeout = 30000
            val input = java.io.BufferedInputStream(socket.getInputStream(), 64 * 1024)
            val out = TrackingOutputStream(java.io.BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
            output = out
            val req = readRequest(input) ?: return
            request = req

            val method = req.method
            val rawPath = req.rawPath
            val path = rawPath.substringBefore("?")
            val queryString = if (rawPath.contains("?")) rawPath.substringAfter("?") else ""
            val headers = req.headers
            val body = req.body

            if (method == "OPTIONS") {
                sendResponse(out, 200, "application/json", "{}")
                return
            }

            if (cachedDeviceId.length <= 5) {
                Log.e(TAG, "Bridge server security error: cachedDeviceId is not initialized or invalid")
                sendResponse(out, 500, "application/json", "{\"error\": \"Server security error: Device ID not initialized or invalid\"}")
                return
            }

            val managedPhone = headers[PhoneAgentMcp.HEADER.lowercase()]
            val clientDeviceId = headers["x-device-id"]
            val authorized = if (managedPhone == null) clientDeviceId == cachedDeviceId
                else path == AndroidAutomationMcpPreset.PATH && PhoneAgentMcp.accepts(appContext!!, managedPhone)
            if (!authorized) {
                Log.w(TAG, "Blocked unauthorized request to $path (missing or invalid X-Device-Id header)")
                sendResponse(out, 401, "application/json", "{\"error\": \"Unauthorized: Invalid or missing X-Device-Id header\"}")
                return
            }

            runBlocking {
                when {
                    path == "/terminal" -> handleMcpHttp(McpEndpoint.TERMINAL, method, body, out)
                    path == AndroidAutomationMcpPreset.PATH -> handleMcpHttp(McpEndpoint.ANDROID, method, body, out,
                        headers[AndroidPhoneReadScope.HEADER.lowercase()].takeIf { managedPhone == null }, managedPhone)
                    path == "/theme" -> handleMcpHttp(McpEndpoint.THEME, method, body, out)
                    path == ai.antigem.data.webpreview.WebPreviewMcp.PATH -> handleMcpHttp(McpEndpoint.WEB_PREVIEW, method, body, out)
                    path == "/api/health" -> {
                        val res = JSONObject().apply {
                            put("status", "ok")
                            put("port", boundPort)
                            put("terminalsCount", LocalTerminalBridge.instance.listSessions().size)
                        }
                        sendResponse(out, 200, "application/json", res.toString())
                    }
                    path.startsWith("/api/terminal/") -> {
                        handleTerminalRest(path.removePrefix("/api/terminal/"), method, body, queryString, out)
                    }
                    else -> {
                        sendResponse(out, 404, "application/json", "{\"error\": \"Not Found\"}")
                    }
                }
            }
        } catch (e: HttpProtocolException) {
            Log.w(TAG, "Protocol error handling client request ${request?.method} ${request?.rawPath}: ${e.message}")
            val out = output
            if (out != null && !out.used) {
                runCatching {
                    sendResponse(
                        out,
                        e.statusCode,
                        "application/json",
                        JSONObject().put("error", e.message ?: "Bad Request").toString()
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error handling client request ${request?.method} ${request?.rawPath}", t)
            val out = output
            val req = request
            if (out != null && req != null && !out.used) {
                runCatching {
                    val path = req.rawPath.substringBefore("?")
                    if (path == "/terminal" || path == AndroidAutomationMcpPreset.PATH || path == "/theme" || path == ai.antigem.data.webpreview.WebPreviewMcp.PATH) {
                        val id = runCatching { JSONObject(req.body).opt("id") }.getOrNull()
                        sendResponse(out, 200, "application/json", jsonRpcError(id, -32603, "Internal error: ${t.message ?: t.javaClass.simpleName}").toString())
                    } else {
                        sendResponse(out, 500, "application/json", JSONObject().put("error", t.message ?: t.javaClass.simpleName).toString())
                    }
                }
            }
        } finally {
            try { output?.flush() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private suspend fun handleMcpHttp(endpoint: McpEndpoint, method: String, body: String, out: OutputStream,
                                      phoneReadScope: String? = null, managedPhone: String? = null) {
        if (method != "POST") {
            sendResponse(out, 405, "application/json", jsonRpcError(null, -32600, "Use POST for MCP requests").toString(), allow = "POST, OPTIONS")
            return
        }
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) {
            val batch = runCatching { JSONArray(trimmed) }.getOrNull()
            if (batch == null) {
                sendResponse(out, 200, "application/json", jsonRpcError(null, -32700, "Parse error").toString())
                return
            }
            val responses = JSONArray()
            for (i in 0 until batch.length()) {
                val item = batch.optJSONObject(i)
                if (item == null) {
                    responses.put(jsonRpcError(null, -32600, "Invalid request"))
                    continue
                }
                if (!item.has("id")) continue
                responses.put(runMcpRequest(item, endpoint, phoneReadScope, managedPhone))
            }
            if (responses.length() == 0) sendResponse(out, 202, "application/json", "")
            else sendResponse(out, 200, "application/json", responses.toString())
            return
        }
        val req = runCatching { JSONObject(trimmed) }.getOrNull()
        when {
            req == null -> sendResponse(out, 200, "application/json", jsonRpcError(null, -32700, "Parse error").toString())
            !req.has("id") -> sendResponse(out, 202, "application/json", "")
            else -> {
                val result = runMcpRequest(req, endpoint, phoneReadScope, managedPhone).toString()
                sendResponse(out, 200, "application/json", result)
            }
        }
    }

    private suspend fun runMcpRequest(req: JSONObject, endpoint: McpEndpoint, phoneReadScope: String?,
                                      managedPhone: String?): JSONObject = try {
        val admitted = managedPhone?.let { token -> { PhoneAgentMcp.accepts(appContext!!, token) } }
        if (admitted?.invoke() == false) jsonRpcError(req.opt("id"), -32001, "Phone access is no longer enabled")
        else handleMcpJsonRpc(req.toString(), endpoint, phoneReadScope, admitted).also { response ->
            if (managedPhone != null && req.optString("method") == "tools/list" &&
                (response.optJSONObject("result")?.optJSONArray("tools")?.length() ?: 0) > 0) {
                PhoneAgentMcp.toolsListed(appContext!!, managedPhone)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "MCP request ${req.optString("method")} failed", t)
        jsonRpcError(req.opt("id"), -32603, "Internal error: ${t.message ?: t.javaClass.simpleName}")
    }

    private fun jsonRpcError(id: Any?, code: Int, message: String): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id ?: JSONObject.NULL)
        put("error", JSONObject().apply {
            put("code", code)
            put("message", message)
        })
    }

    private fun sendResponse(
        out: OutputStream,
        statusCode: Int,
        contentType: String,
        body: String,
        allow: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val statusText = when (statusCode) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val header = "HTTP/1.1 $statusCode $statusText\r\n" +
                "Content-Type: $contentType; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                (allow?.let { "Allow: $it\r\n" } ?: "") +
                extraHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type, X-Device-Id\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private suspend fun handleMcpJsonRpc(body: String, endpoint: McpEndpoint, phoneReadScope: String?,
                                         admitted: (() -> Boolean)?): JSONObject {
        val req = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
        val id = req.opt("id")
        val jsonrpc = req.optString("jsonrpc", "2.0")
        val method = req.optString("method", "")

        val res = JSONObject().apply {
            put("jsonrpc", jsonrpc)
            if (id != null) put("id", id)
        }

        // Let a connected client discover the tools before Accessibility is ready.
        // Calls still take the original readiness, authorization and approval path.
        if (endpoint == McpEndpoint.ANDROID && method !in setOf("ping", "initialize", "tools/list")) {
            ai.antigem.data.automation.AndroidAutomation.notReadyMessage(appContext!!)?.let { return jsonRpcError(id, -32001, it) }
        }

        when (method) {
            "initialize" -> {
                val result = JSONObject().apply {
                    put("protocolVersion", "2024-11-05")
                    if (endpoint == McpEndpoint.ANDROID) put("instructions", ai.antigem.data.automation.AndroidAutomation.INSTRUCTIONS)
                    LocalMcpRegistry.providerFor(endpoint)?.instructions(appContext)?.takeIf { it.isNotBlank() }?.let {
                        put("instructions", it)
                    }
                    put("capabilities", JSONObject().apply {
                        put("tools", JSONObject())
                    })
                    put("serverInfo", JSONObject().apply {
                        put("name", endpoint.serverName)
                        put("version", "1.0.0")
                    })
                }
                res.put("result", result)
            }
            "ping" -> {
                res.put("result", JSONObject())
            }
            "tools/list" -> {
                res.put("result", JSONObject().apply {
                    put("tools", getMcpToolsList(endpoint))
                })
            }
            "tools/call" -> {
                val params = req.optJSONObject("params") ?: JSONObject()
                val toolName = params.optString("name", "")
                val availableTools = getMcpToolsList(endpoint)
                val toolExists = (0 until availableTools.length()).any {
                    availableTools.getJSONObject(it).getString("name") == toolName
                } || (LocalMcpRegistry.providerFor(endpoint)?.isHiddenTool(toolName) == true)
                if (!toolExists) {
                    res.put("error", JSONObject().apply {
                        put("code", -32601)
                        put("message", "Tool '$toolName' is not available on ${endpoint.serverName}")
                    })
                } else {
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    val result = if (endpoint == McpEndpoint.ANDROID) {
                        val scopedRead = if (phoneReadScope != null && toolName == AndroidPhoneReadScope.TOOL) {
                            val threadId = params.optJSONObject("_meta")?.optString("threadId")
                            val verify = { AndroidPhoneReadScope.allows(phoneReadScope, threadId) }
                            verify
                        } else null
                        ai.antigem.data.automation.AndroidAutomation.call(appContext!!, toolName, args, scopedRead, admitted)
                    } else executeMcpToolCall(toolName, args)
                    res.put("result", result)
                }
            }
            else -> {
                res.put("error", JSONObject().apply {
                    put("code", -32601)
                    put("message", "Method not found: $method")
                })
            }
        }
        return res
    }

    private suspend fun getMcpToolsList(endpoint: McpEndpoint): JSONArray {
        LocalMcpRegistry.providerFor(endpoint)?.let { return it.tools(appContext!!) }
        if (endpoint == McpEndpoint.ANDROID) return ai.antigem.data.automation.AndroidAutomation.tools()
        val tools = JSONArray()
        if (endpoint == McpEndpoint.TERMINAL) {
            tools.put(JSONObject().apply {
                put("name", "terminal_list_sessions")
                put("description", "List all active in-app terminal sessions (tmux windows & local PTYs) with their paths and status.")
                put("inputSchema", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject())
                })
            })
            tools.put(JSONObject().apply {
                put("name", "terminal_send_command")
                put("description", "Send a command (e.g. npm run dev, git status) or control key (Ctrl+C) to a live in-app terminal session.")
                put("inputSchema", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("session_id", JSONObject().apply { put("type", "string"); put("description", "Session ID or name") })
                        put("command", JSONObject().apply { put("type", "string"); put("description", "Command line to execute") })
                        put("control_key", JSONObject().apply { put("type", "string"); put("description", "Optional control key (e.g. CTRL+C, CTRL+D, ENTER)") })
                        put("append_enter", JSONObject().apply { put("type", "boolean"); put("description", "Append Enter key (default true)") })
                    })
                })
            })
            tools.put(JSONObject().apply {
                put("name", "terminal_read_output")
                put("description", "Read terminal output from a live in-app terminal session. Supports structured 'last_command' mode (returns last executed command, running status, and its direct output) or 'raw' mode (returns full raw transcript).")
                put("inputSchema", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("session_id", JSONObject().apply { put("type", "string"); put("description", "Optional session ID (defaults to active session)") })
                        put("mode", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray().apply { put("last_command"); put("raw") })
                            put("description", "Output mode: 'last_command' (default, returns structured JSON of last command and its output) or 'raw' (returns unparsed transcript buffer).")
                        })
                        put("lines_count", JSONObject().apply { put("type", "integer"); put("description", "Max lines to return (default 100)") })
                    })
                })
            })
            tools.put(JSONObject().apply {
                put("name", "terminal_create_session")
                put("description", "Create a new named terminal tab in the app.")
                put("inputSchema", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("working_dir", JSONObject().apply { put("type", "string") })
                        put("force_shell", JSONObject().apply { put("type", "string") })
                    })
                })
            })
            tools.put(JSONObject().apply {
                put("name", "terminal_kill_process")
                put("description", "Send a termination signal (SIGINT/Ctrl+C, SIGTERM, or SIGKILL) to stop a running process in the terminal (e.g. npm run dev, python, long tasks).")
                put("inputSchema", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("session_id", JSONObject().apply { put("type", "string"); put("description", "Session ID or name") })
                        put("signal", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray().apply { put("SIGINT"); put("SIGTERM"); put("SIGKILL"); put("CTRL+C") })
                            put("description", "Signal to send (default SIGINT / Ctrl+C)")
                        })
                    })
                })
            })
            tools.put(JSONObject().apply {
                put("name", "terminal_close_session")
                put("description", "Close and destroy an entire terminal session tab.")
                put("inputSchema", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("session_id", JSONObject().apply { put("type", "string"); put("description", "Session ID to close") })
                    })
                    put("required", JSONArray().apply { put("session_id") })
                })
            })
        }
        return tools
    }

    private suspend fun executeMcpToolCall(toolName: String, args: JSONObject): JSONObject {
        LocalMcpRegistry.providerForTool(toolName)?.let { return it.callTool(appContext!!, toolName, args) }

        val tBridge = LocalTerminalBridge.instance
        val content = JSONArray()

        try {
            when (toolName) {
                "terminal_list_sessions" -> {
                    val sessions = tBridge.listSessionsJson()
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", sessions.toString(2))
                    })
                }
                "terminal_send_command" -> {
                    val sessionId = args.optString("session_id").ifBlank { null }
                    val command = args.optString("command", "")
                    val ctrlKey = args.optString("control_key").ifBlank { null }
                    val appendEnter = args.optBoolean("append_enter", true)

                    if (!ctrlKey.isNullOrBlank()) {
                        val res = tBridge.sendControlKey(sessionId, ctrlKey)
                        content.put(JSONObject().apply {
                            put("type", "text")
                            put("text", if (res.isSuccess) "Sent control key $ctrlKey" else "Failed: ${res.exceptionOrNull()?.message}")
                        })
                    } else {
                        val res = tBridge.sendCommand(sessionId, command, appendEnter)
                        content.put(JSONObject().apply {
                            put("type", "text")
                            put("text", if (res.isSuccess) "Sent command to terminal" else "Failed: ${res.exceptionOrNull()?.message}")
                        })
                    }
                }
                "terminal_kill_process" -> {
                    val sessionId = args.optString("session_id").ifBlank { null }
                    val signal = args.optString("signal", "SIGINT")
                    val res = tBridge.killProcess(sessionId, signal)
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) "Sent $signal to terminate running process" else "Failed to kill process: ${res.exceptionOrNull()?.message}")
                    })
                }
                "terminal_close_session" -> {
                    val sessionId = args.optString("session_id", "")
                    val res = tBridge.closeSession(sessionId)
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) "Closed terminal session $sessionId" else "Failed to close session: ${res.exceptionOrNull()?.message}")
                    })
                }
                "terminal_read_output" -> {
                    val sessionId = args.optString("session_id").ifBlank { null }
                    val linesCount = args.optInt("lines_count", 100)
                    val mode = args.optString("mode", "last_command")
                    if (mode == "raw") {
                        val res = tBridge.readTranscript(sessionId, linesCount)
                        content.put(JSONObject().apply {
                            put("type", "text")
                            put("text", if (res.isSuccess) res.getOrNull() ?: "" else "Error: ${res.exceptionOrNull()?.message}")
                        })
                    } else {
                        val res = tBridge.getLastExecution(sessionId, linesCount)
                        content.put(JSONObject().apply {
                            put("type", "text")
                            put("text", if (res.isSuccess) res.getOrNull()!!.toString(2) else "Error: ${res.exceptionOrNull()?.message}")
                        })
                    }
                }
                "terminal_create_session" -> {
                    val workingDir = args.optString("working_dir").ifBlank { null }
                    val forceShell = args.optString("force_shell").ifBlank { null }
                    val res = tBridge.createSession(workingDir, forceShell)
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) res.getOrNull()!!.toJsonObject().toString(2) else "Error: ${res.exceptionOrNull()?.message}")
                    })
                }
                else -> {
                    return JSONObject().apply {
                        put("isError", true)
                        put("content", JSONArray().apply {
                            put(JSONObject().apply {
                                put("type", "text")
                                put("text", "Unknown tool: $toolName")
                            })
                        })
                    }
                }
            }
        } catch (e: Exception) {
            return JSONObject().apply {
                put("isError", true)
                put("content", JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "text")
                        put("text", "Tool execution error: ${e.message}")
                    })
                })
            }
        }

        return JSONObject().apply {
            put("content", content)
        }
    }

    private suspend fun handleTerminalRest(
        subPath: String,
        httpMethod: String,
        body: String,
        query: String,
        out: OutputStream
    ) {
        val tBridge = LocalTerminalBridge.instance
        val bodyJson = try { JSONObject(body) } catch (_: Exception) { JSONObject() }

        when (subPath) {
            "sessions" -> {
                sendResponse(out, 200, "application/json", tBridge.listSessionsJson().toString())
            }
            "send" -> {
                val sessionId = bodyJson.optString("session_id").ifBlank { null }
                val cmd = bodyJson.optString("command", "")
                val ctrlKey = bodyJson.optString("control_key").ifBlank { null }
                val appendEnter = bodyJson.optBoolean("append_enter", true)

                val res = if (!ctrlKey.isNullOrBlank()) {
                    tBridge.sendControlKey(sessionId, ctrlKey)
                } else {
                    tBridge.sendCommand(sessionId, cmd, appendEnter)
                }
                sendResponse(out, if (res.isSuccess) 200 else 500, "application/json", "{\"success\": ${res.isSuccess}}")
            }
            "read" -> {
                val sessionId = bodyJson.optString("session_id").ifBlank { null }
                val lines = bodyJson.optInt("lines_count", 100)
                val mode = bodyJson.optString("mode", "last_command")
                if (mode == "raw") {
                    val res = tBridge.readTranscript(sessionId, lines)
                    if (res.isSuccess) {
                        val json = JSONObject().apply {
                            put("success", true)
                            put("transcript", res.getOrNull())
                        }
                        sendResponse(out, 200, "application/json", json.toString())
                    } else {
                        sendResponse(out, 500, "application/json", "{\"error\": \"${res.exceptionOrNull()?.message}\"}")
                    }
                } else {
                    val res = tBridge.getLastExecution(sessionId, lines)
                    if (res.isSuccess) {
                        val json = JSONObject().apply {
                            put("success", true)
                            put("execution", res.getOrNull())
                        }
                        sendResponse(out, 200, "application/json", json.toString())
                    } else {
                        sendResponse(out, 500, "application/json", "{\"error\": \"${res.exceptionOrNull()?.message}\"}")
                    }
                }
            }
            "create" -> {
                val workingDir = bodyJson.optString("working_dir").ifBlank { null }
                val forceShell = bodyJson.optString("force_shell").ifBlank { null }
                val res = tBridge.createSession(workingDir, forceShell)
                if (res.isSuccess) {
                    sendResponse(out, 200, "application/json", res.getOrNull()!!.toJsonObject().toString())
                } else {
                    sendResponse(out, 500, "application/json", "{\"error\": \"${res.exceptionOrNull()?.message}\"}")
                }
            }
            else -> {
                sendResponse(out, 404, "application/json", "{\"error\": \"Unknown terminal API\"}")
            }
        }
    }
}
