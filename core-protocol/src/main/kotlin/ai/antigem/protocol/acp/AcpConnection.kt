package ai.antigem.protocol.acp

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class AcpRpcException(val error: JsonElement) : IOException(error.toString())

/** Handles native ACP messages. Incoming objects retain extension and unknown fields. */
class AcpConnection(
    private val transport: Transport,
    private val onNotification: suspend (JsonObject) -> Unit,
    private val onPermission: suspend (JsonObject) -> JsonObject,
    private val onDiagnostic: (String) -> Unit,
    private val onClosed: () -> Unit = {},
    private val onElicitation: (suspend (JsonObject) -> JsonObject)? = null,
    // Optional ordered admission: signal registered immediately after recording
    // or rejecting a request; never wait for user input before signalling.
    private val onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
    private val urlElicitation: Boolean = false,
) : Closeable {
    interface Transport {
        val isOpen: Boolean
        fun send(message: String)
        suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String?
        fun close(force: Boolean)
    }
    val supportsFormElicitation: Boolean get() = onElicitation != null
    val supportsUrlElicitation: Boolean get() = onElicitation != null && urlElicitation
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class PendingRequest(
        val reply: CompletableDeferred<JsonElement>,
        val beforeReply: (suspend (JsonElement) -> Unit)?,
        val method: String,
        val sessionId: String?,
    )
    private val pending = ConcurrentHashMap<Long, PendingRequest>()
    private val incoming = ConcurrentHashMap<JsonElement, Job>()
    private val incomingRequestScopes = ConcurrentHashMap<JsonElement, Long>()
    // Completion IDs are opaque and local to this connection; never retain URLs.
    private val acceptedUrlIds = linkedSetOf<String>()
    private val nextId = AtomicLong()
    private val closed = AtomicBoolean()
    val hasInFlightRequests: Boolean get() = pending.isNotEmpty() || incoming.isNotEmpty()

    val isOpen: Boolean get() = !closed.get() && transport.isOpen

    init {
        scope.launch {
            var failureReason: String? = null
            try {
                failureReason = transport.receive(::receive, onDiagnostic)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Do not include malformed raw protocol payloads (which may
                // include credentials) in the chat or diagnostic log.
                failureReason = "ACP protocol stream failed (${failure.javaClass.simpleName})"
            } finally {
                shutdown(force = true, reason = failureReason ?: "ACP CLI closed its protocol output")
            }
        }
    }

    /** Pass null for a long-running prompt whose cancellation is driven by session/cancel. */
    suspend fun request(
        method: String,
        params: JsonObject,
        timeoutMillis: Long? = 30_000,
        onDispatched: (() -> Unit)? = null,
        beforeWrite: (() -> Unit)? = null,
        beforeReply: (suspend (JsonElement) -> Unit)? = null,
    ): JsonElement {
        if (closed.get()) throw EOFException("ACP connection is closed")
        val id = nextId.incrementAndGet()
        val reply = CompletableDeferred<JsonElement>()
        pending[id] = PendingRequest(reply, beforeReply, method,
            (params["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
        val writeDeadline = scope.launch {
            delay(timeoutMillis ?: 30_000)
            shutdown(force = true)
        }
        try {
            // Shutdown may have raced with registration after the initial check.
            if (closed.get()) throw EOFException("ACP connection is closed")
            val payload = message(method, params, id)
            if (beforeWrite == null) {
                write(payload)
                writeDeadline.cancel()
                onDispatched?.invoke()
            } else {
                write(payload, beforeWrite) {
                    writeDeadline.cancel()
                    onDispatched?.invoke()
                }
            }
            return if (timeoutMillis == null) {
                val livenessGuard = scope.launch {
                    while (!reply.isCompleted) {
                        delay(5_000L)
                        if (!transport.isOpen || closed.get()) {
                            shutdown(force = true, reason = "ACP transport disconnected")
                            break
                        }
                    }
                }
                try {
                    reply.await()
                } finally {
                    livenessGuard.cancel()
                }
            } else withTimeout(timeoutMillis) { reply.await() }
        } catch (failure: TimeoutCancellationException) {
            shutdown(force = true, reason = "ACP request timed out: $method")
            throw IOException("ACP request timed out: $method", failure)
        } finally {
            writeDeadline.cancel()
            pending.remove(id)
            // A request-scoped dialog cannot outlive the RPC that owns it.
            incomingRequestScopes.entries.filter { it.value == id }.forEach { cancelIncoming(it.key) }
        }
    }

    suspend fun notify(method: String, params: JsonObject) {
        val deadline = scope.launch { delay(5_000); shutdown(force = true) }
        try {
            write(message(method, params))
        } finally {
            deadline.cancel()
        }
    }

    private fun message(method: String, params: JsonObject, id: Long? = null) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        put("params", params)
        if (id != null) put("id", id)
    }

    private suspend fun write(
        message: JsonObject,
        beforeWrite: (() -> Unit)? = null,
        onWritten: (() -> Unit)? = null,
    ) {
        val caller = currentCoroutineContext()
        withContext(Dispatchers.IO) {
            val encoded = message.toString()
            if (beforeWrite != null) withContext(caller) { beforeWrite() }
            ensureActive()
            if (closed.get()) throw EOFException("ACP connection is closed")
            transport.send(encoded)
            // After a successful write, cancellation must not turn the same
            // payload into an unsent, retryable draft. Report on the caller's dispatcher.
            if (onWritten != null) withContext(caller + NonCancellable) { onWritten() }
        }
    }

    private suspend fun receive(line: String) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return
        if (!trimmed.startsWith("{")) {
            onDiagnostic(line)
            return
        }
        val parsed = try {
            Json.parseToJsonElement(trimmed)
        } catch (_: Exception) {
            onDiagnostic(line)
            return
        }
        val message = parsed as? JsonObject
            ?: throw IOException("Expected an ACP JSON-RPC object")
        if (message["jsonrpc"] != JsonPrimitive("2.0")) throw IOException("Invalid JSON-RPC version")
        val method = (message["method"] as? JsonPrimitive)?.content
        val id = message["id"]
        when {
            method == "$/cancel_request" && id == null -> {
                val requestId = (message["params"] as? JsonObject)?.get("requestId")
                if (requestId != null) cancelIncoming(requestId)
            }
            method == "elicitation/complete" && id == null -> {
                val completedId = (message["params"] as? JsonObject)?.get("elicitationId") as? JsonPrimitive
                if (completedId?.isString == true &&
                    synchronized(acceptedUrlIds) { acceptedUrlIds.remove(completedId.content) }) {
                    onNotification(message)
                }
            }
            method != null && id == null -> onNotification(message)
            method != null && id != null -> {
                val ordered = onOrderedInteraction != null &&
                    (method == "session/request_permission" || method == "elicitation/create" && supportsFormElicitation)
                val registered = if (ordered) CompletableDeferred<Unit>() else null
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    answer(method, id, message, registered)
                }
                if (incoming.putIfAbsent(id, job) == null) {
                    if (method == "elicitation/create") {
                        val parent = ((message["params"] as? JsonObject)?.get("requestId") as? JsonPrimitive)
                            ?.takeUnless { it.isString }?.longOrNull
                        if (parent != null) incomingRequestScopes[id] = parent
                    }
                    job.invokeOnCompletion {
                        incoming.remove(id, job)
                        incomingRequestScopes.remove(id)
                        registered?.complete(Unit)
                    }
                    job.start()
                    // Only admission is ordered; the actual response remains
                    // concurrent so notifications and cancellation never wait on UI.
                    if (registered != null) withTimeout(5_000) { registered.await() }
                } else job.cancel()
            }
            else -> {
                val requestId = (id as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                val pendingRequest = pending[requestId ?: return] ?: return
                val reply = pendingRequest.reply
                val error = message["error"]
                val result = message["result"]
                when {
                    error != null -> reply.completeExceptionally(AcpRpcException(error))
                    result != null -> {
                        // Process the successful response boundary on the reader,
                        // before completing the waiter or reading the next event.
                        // A load replay ends here, not when the caller resumes.
                        if (!reply.isCompleted && pendingRequest.beforeReply != null) {
                            try {
                                pendingRequest.beforeReply.invoke(result)
                            } catch (failure: CancellationException) {
                                throw failure
                            } catch (failure: Exception) {
                                reply.completeExceptionally(failure)
                                shutdown(force = true, reason = "ACP response boundary handler failed")
                                return
                            }
                        }
                        reply.complete(result)
                    }
                    else -> reply.completeExceptionally(IOException("Missing JSON-RPC result"))
                }
            }
        }
    }

    private fun cancelIncoming(id: JsonElement) {
        val job = incoming.remove(id) ?: return
        incomingRequestScopes.remove(id)
        job.cancel()
        scope.launch {
            sendResponse(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("error", buildJsonObject {
                    put("code", -32800)
                    put("message", "Request cancelled")
                })
            })
        }
    }

    /** Resolve request-scoped interactions only against a live RPC on this connection. */
    fun pendingRequestScope(id: JsonElement?): Pair<String, String?>? {
        val numeric = (id as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return null
        val request = pending[numeric]?.takeUnless { it.reply.isCompleted } ?: return null
        return request.method to request.sessionId
    }

    private fun supportedElicitation(message: JsonObject): Boolean {
        val params = message["params"] as? JsonObject ?: return false
        val modeSupported = when (params["mode"]) {
            JsonPrimitive("form") -> supportsFormElicitation
            JsonPrimitive("url") -> supportsUrlElicitation
            else -> false
        }
        if (!modeSupported) return false
        val session = (params["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return if (params.containsKey("requestId")) {
            !params.containsKey("sessionId") && !params.containsKey("toolCallId") && pendingRequestScope(params["requestId"]) != null
        } else !session.isNullOrBlank()
    }

    private suspend fun answer(method: String, id: JsonElement, message: JsonObject,
        registered: CompletableDeferred<Unit>? = null) {
        val response = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            val handler = when (method) {
                "session/request_permission" -> onPermission
                "elicitation/create" -> onElicitation
                else -> null
            }
            if (method == "elicitation/create" && !supportedElicitation(message)) {
                put("error", buildJsonObject {
                    put("code", -32602)
                    put("message", "Unsupported elicitation mode or invalid scope")
                })
            } else if (handler == null) {
                put("error", buildJsonObject {
                    put("code", -32601)
                    put("message", "Method not supported")
                })
            } else {
                try {
                    val ordered = onOrderedInteraction
                    val result = if (registered != null && ordered != null) {
                        ordered(message) { registered.complete(Unit) }
                    } else handler(message)
                    put("result", result)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    put("error", buildJsonObject {
                        put("code", -32603)
                        put("message", "Client interaction handler failed")
                    })
                }
            }
        }
        val job = currentCoroutineContext()[Job] ?: return
        if (!incoming.remove(id, job)) return
        incomingRequestScopes.remove(id)
        if (method == "elicitation/create" &&
            (response["result"] as? JsonObject)?.get("action") == JsonPrimitive("accept")) {
            val params = message["params"] as? JsonObject
            val urlId = params?.get("elicitationId") as? JsonPrimitive
            if (params?.get("mode") == JsonPrimitive("url") && urlId?.isString == true) {
                synchronized(acceptedUrlIds) {
                    // Completion is optional. Bound outstanding IDs on long-lived connections.
                    if (acceptedUrlIds.size >= 256) acceptedUrlIds.firstOrNull()?.let { acceptedUrlIds.remove(it) }
                    acceptedUrlIds.add(urlId.content)
                }
            }
        }
        sendResponse(response)
    }

    private suspend fun sendResponse(response: JsonObject) {
        // Client replies (including withdrawn approvals) need the same bounded
        // write policy as outbound requests. Do not wait forever on a full pipe.
        val deadline = scope.launch {
            delay(5_000)
            shutdown(force = true, reason = "ACP response write timed out")
        }
        try {
            write(response)
        } catch (_: IOException) {
            close()
        } finally {
            deadline.cancel()
        }
    }

    override fun close() = shutdown(force = false)

    private fun shutdown(force: Boolean, reason: String = "ACP process stopped") {
        if (!closed.compareAndSet(false, true)) return
        pending.values.forEach { it.reply.completeExceptionally(EOFException(reason)) }
        scope.cancel()
        synchronized(acceptedUrlIds) { acceptedUrlIds.clear() }
        incomingRequestScopes.clear()
        runCatching { transport.close(force) }
        // An observer failure must not prevent the owner from requesting cleanup.
        runCatching { onClosed() }
    }
}
