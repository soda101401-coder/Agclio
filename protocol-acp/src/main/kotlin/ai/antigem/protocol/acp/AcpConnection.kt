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

/** Owns a single ACP stdio process. Incoming objects retain extension and unknown fields. */
class AcpConnection(
    private val process: Process,
    private val onNotification: suspend (JsonObject) -> Unit,
    private val onPermission: suspend (JsonObject) -> JsonObject,
    private val onDiagnostic: (String) -> Unit,
    private val terminateTree: () -> Unit = { if (process.isAlive) process.destroyForcibly() },
    private val onClosed: () -> Unit = {},
    private val onElicitation: (suspend (JsonObject) -> JsonObject)? = null,
    // Optional ordered admission: signal registered immediately after recording
    // or rejecting a request; never wait for user input before signalling.
    private val onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
    private val terminals: AcpV1TerminalHandler? = null,
) : Closeable {
    // A handler alone does not authorize commands until this connection
    // has successfully negotiated v1 and explicitly advertised the capability.
    private val terminalNegotiated = AtomicBoolean(false)
    internal val canAdvertiseTerminals: Boolean get() = terminals != null
    internal fun enableNegotiatedTerminals() { if (terminals != null) terminalNegotiated.set(true) }
    val supportsFormElicitation: Boolean get() = onElicitation != null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class PendingRequest(
        val reply: CompletableDeferred<JsonElement>,
        val beforeReply: (suspend (JsonElement) -> Unit)?,
    )
    private val pending = ConcurrentHashMap<Long, PendingRequest>()
    private val incoming = ConcurrentHashMap<JsonElement, Job>()
    private val nextId = AtomicLong()
    private val closed = AtomicBoolean()
    private val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
    val isOpen: Boolean get() = !closed.get() && process.isAlive

    init {
        scope.launch {
            process.waitFor()
            // A surviving child may still hold stdout open after the Agent exits.
            // Give the reader a bounded chance to consume final protocol responses;
            // EOF is not a prerequisite for resolving an exited connection.
            val exit = process.exitValue()
            requestTreeTermination()
            delay(2_000)
            shutdown(force = true, reason = "ACP CLI exited (code $exit); protocol drain deadline reached")
        }
        scope.launch {
            var failureReason: String? = null
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) receive(reader.readLine() ?: break)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Do not include malformed raw protocol payloads (which may
                // include credentials) in the chat or diagnostic log.
                failureReason = "ACP protocol stream failed (${failure.javaClass.simpleName})"
            } finally {
                val exit = runCatching { process.exitValue() }.getOrNull()
                val reason = failureReason ?: exit?.let { "ACP CLI exited (code $it)" }
                    ?: "ACP CLI closed its protocol output"
                shutdown(force = true, reason = reason)
            }
        }
        scope.launch {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach(onDiagnostic)
                }
            } catch (failure: IOException) {
                if (!closed.get()) onDiagnostic("ACP stderr: ${failure.message}")
            }
        }
    }

    /** Pass null for a long-running prompt whose cancellation is driven by session/cancel. */
    suspend fun request(
        method: String,
        params: JsonObject,
        timeoutMillis: Long? = 30_000,
        onDispatched: (() -> Unit)? = null,
        beforeReply: (suspend (JsonElement) -> Unit)? = null,
    ): JsonElement {
        if (closed.get()) throw EOFException("ACP connection is closed")
        val id = nextId.incrementAndGet()
        val reply = CompletableDeferred<JsonElement>()
        pending[id] = PendingRequest(reply, beforeReply)
        val writeDeadline = scope.launch {
            delay(timeoutMillis ?: 30_000)
            shutdown(force = true)
        }
        try {
            // Shutdown may have raced with registration after the initial check.
            if (closed.get()) throw EOFException("ACP connection is closed")
            write(message(method, params, id))
            writeDeadline.cancel()
            onDispatched?.invoke()
            return if (timeoutMillis == null) reply.await()
            else withTimeout(timeoutMillis) { reply.await() }
        } catch (failure: TimeoutCancellationException) {
            shutdown(force = true, reason = "ACP request timed out: $method")
            throw IOException("ACP request timed out: $method", failure)
        } finally {
            writeDeadline.cancel()
            pending.remove(id)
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

    private suspend fun write(message: JsonObject) = withContext(Dispatchers.IO) {
        synchronized(writer) {
            if (closed.get()) throw EOFException("ACP connection is closed")
            writer.write(message.toString())
            writer.write("\n")
            writer.flush()
        }
    }

    private suspend fun receive(line: String) {
        val message = Json.parseToJsonElement(line) as? JsonObject
            ?: throw IOException("Expected an ACP JSON-RPC object")
        if (message["jsonrpc"] != JsonPrimitive("2.0")) throw IOException("Invalid JSON-RPC version")
        val method = (message["method"] as? JsonPrimitive)?.content
        val id = message["id"]
        when {
            method == "$/cancel_request" && id == null -> {
                val requestId = (message["params"] as? JsonObject)?.get("requestId")
                val job = requestId?.let(incoming::remove)
                if (job != null) {
                    job.cancel()
                    scope.launch {
                        sendResponse(buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", requestId)
                            put("error", buildJsonObject {
                                put("code", -32800)
                                put("message", "Request cancelled")
                            })
                        })
                    }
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
                    job.invokeOnCompletion {
                        incoming.remove(id, job)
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

    private suspend fun answer(method: String, id: JsonElement, message: JsonObject,
        registered: CompletableDeferred<Unit>? = null) {
        val response = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            val handler = when (method) {
                "session/request_permission" -> onPermission
                "elicitation/create" -> onElicitation
                in AcpV1Terminals.methods -> if (terminalNegotiated.get() && terminals != null) {
                    { request -> AcpV1Terminals.dispatch(terminals, method, request) }
                } else null
                else -> null
            }
            if (handler == null) {
                put("error", buildJsonObject {
                    put("code", -32601)
                    put("message", "Method not supported")
                })
            } else if (method == "elicitation/create" &&
                (message["params"] as? JsonObject)?.get("mode") != JsonPrimitive("form")) {
                put("error", buildJsonObject {
                    put("code", -32602)
                    put("message", "Unsupported elicitation mode")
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
                } catch (failure: AcpTerminalRequestException) {
                    put("error", buildJsonObject {
                        put("code", failure.code)
                        put("message", failure.message ?: "Terminal request failed")
                    })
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

    private fun requestTreeTermination() {
        try {
            terminateTree()
        } catch (_: Exception) {
            // A termination request is not confirmation of process exit.
            // Keep connection shutdown independent of a failed cleanup callback.
            runCatching { onDiagnostic("ACP process tree termination could not be requested") }
        }
    }

    override fun close() = shutdown(force = false)

    private fun shutdown(force: Boolean, reason: String = "ACP process stopped") {
        if (!closed.compareAndSet(false, true)) return
        pending.values.forEach { it.reply.completeExceptionally(EOFException(reason)) }
        scope.cancel()
        if (force) {
            requestTreeTermination()
        } else {
            CoroutineScope(Dispatchers.IO).launch {
                val deadline = launch {
                    delay(750)
                    requestTreeTermination()
                }
                try {
                    process.outputStream.close()
                    process.waitFor()
                    requestTreeTermination()
                } catch (_: IOException) {
                    requestTreeTermination()
                } finally {
                    deadline.cancel()
                }
            }
        }
        // A terminal handler owns its connection-scoped command references.
        // Close must initiate cleanup without waiting on protocol reader jobs.
        runCatching { terminals?.close() }
        // An observer failure must not prevent the owner from requesting cleanup.
        runCatching { onClosed() }
    }
}
