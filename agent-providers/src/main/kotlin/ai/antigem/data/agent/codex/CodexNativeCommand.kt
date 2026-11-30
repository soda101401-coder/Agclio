package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface CodexNativeCommandEvent {
    data object Attached : CodexNativeCommandEvent
    data class Output(val stream: String, val deltaBase64: String, val capReached: Boolean) : CodexNativeCommandEvent
    data class Unconfirmed(val reason: String) : CodexNativeCommandEvent
}

/** One connection-scoped command on a pinned App Server generation.
 * Observe Attached before run(); do not reuse a process ID or replay a lost dispatch.
 * Output is streamed as bytes, not independently decoded UTF-8 chunks. */
class CodexNativeCommand internal constructor(
    private val client: CodexBridgeClient,
    private val binding: RustCodexRuntime.Binding,
    argv: List<String>, cwd: String, private val tty: Boolean,
    rows: Int, cols: Int, private val timeoutMs: Int
) {
    val processId: String = UUID.randomUUID().toString()
    private val params = CodexNativeCommandProtocol.start(processId, argv, cwd, tty, rows, cols, timeoutMs)
    private val started = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val observing = AtomicBoolean(false)
    private val streamAttached = AtomicBoolean(false)

    fun outputEvents(): Flow<CodexNativeCommandEvent> = flow {
        check(observing.compareAndSet(false, true)) { "Native output already has an observer" }
        try {
            var attached = false
            var next: Long? = null
            var broken = false
            client.eventsOnBinding(-1, binding).collect { event ->
                if (broken) return@collect
                when (event) {
                    CodexSocketEvent.Opened -> Unit
                    is CodexSocketEvent.Closed -> {
                        broken = true
                        streamAttached.set(false)
                        emit(CodexNativeCommandEvent.Unconfirmed(event.error ?: "Native event stream closed"))
                    }
                    is CodexSocketEvent.Frame -> {
                        val frame = event.frame
                        val type = frame["type"].string()
                        if (type == "bridge_state") {
                            val state = frame["state"] as? JsonObject
                            if (!attached && frame["event"].string() == "attached" &&
                                state?.get("generation").number() == binding.generation &&
                                state?.get("running") == JsonPrimitive(true) &&
                                state?.get("next_seq").number() != null) {
                                next = state?.get("next_seq").number()
                                attached = true
                                streamAttached.set(true)
                                emit(CodexNativeCommandEvent.Attached)
                            } else {
                                broken = true
                                streamAttached.set(false)
                                emit(CodexNativeCommandEvent.Unconfirmed("App Server state changed"))
                            }
                        } else if (type == "bridge_line") {
                            val seq = frame["seq"].number()
                            if (!attached || seq == null || seq != next) {
                                broken = true
                                streamAttached.set(false)
                                emit(CodexNativeCommandEvent.Unconfirmed("Native event sequence gap"))
                            } else {
                                next = seq + 1
                                val data = frame["data"] as? JsonObject
                                val body = data?.get("params") as? JsonObject
                                if (data?.get("method").string() == "command/exec/outputDelta" &&
                                    body?.get("processId").string() == processId) {
                                    val output = CodexNativeCommandProtocol.output(body, processId)
                                    if (output == null) {
                                        broken = true
                                        streamAttached.set(false)
                                        emit(CodexNativeCommandEvent.Unconfirmed("Malformed native output"))
                                    } else emit(output)
                                }
                            }
                        }
                    }
                }
            }
            if (!broken) emit(CodexNativeCommandEvent.Unconfirmed("Native event stream ended"))
        } finally {
            streamAttached.set(false)
            observing.set(false)
        }
    }

    /** The final RPC result contains exitCode. Stream completion is independent of RPC completion. */
    suspend fun run(): Result<JsonElement> {
        check(streamAttached.get()) { "Attach native output before dispatch" }
        check(started.compareAndSet(false, true)) { "Native command was already dispatched" }
        return try {
            client.rpc("command/exec", params, timeoutMs.toLong() + 12_000, binding)
        } finally { finished.set(true) }
    }

    private fun active() = check(started.get() && !finished.get()) { "Native command is not awaiting a result" }

    suspend fun write(deltaBase64: String?, closeStdin: Boolean = false): Result<JsonElement> {
        active()
        require(deltaBase64 != null || closeStdin)
        require(deltaBase64 == null || deltaBase64.length <= 16_384)
        return client.rpc("command/exec/write", buildJsonObject {
            put("processId", processId)
            deltaBase64?.let { put("deltaBase64", it) }
            if (closeStdin) put("closeStdin", true)
        }, 8_000, binding)
    }

    suspend fun resize(rows: Int, cols: Int): Result<JsonElement> {
        active()
        require(tty)
        return client.rpc("command/exec/resize", buildJsonObject {
            put("processId", processId)
            put("size", CodexNativeCommandProtocol.size(rows, cols))
        }, 8_000, binding)
    }

    /** Also allowed after an unknown run outcome, without redispatching the command. */
    suspend fun terminate(): Result<JsonElement> {
        check(started.get())
        return client.rpc("command/exec/terminate", buildJsonObject { put("processId", processId) }, 8_000, binding)
    }
}

internal object CodexNativeCommandProtocol {
    fun size(rows: Int, cols: Int): JsonObject {
        require(rows in 1..1000 && cols in 1..1000)
        return buildJsonObject { put("rows", rows); put("cols", cols) }
    }

    fun start(id: String, argv: List<String>, cwd: String, tty: Boolean,
        rows: Int, cols: Int, timeoutMs: Int): JsonObject {
        require(id.isNotBlank() && argv.isNotEmpty() && argv.first().isNotBlank())
        require(argv.none { '\u0000' in it } && cwd.startsWith("/") && '\u0000' !in cwd)
        require(timeoutMs in 1_000..120_000)
        return buildJsonObject {
            put("processId", id)
            put("command", JsonArray(argv.map { JsonPrimitive(it) }))
            put("cwd", cwd)
            put("streamStdoutStderr", true)
            put("streamStdin", true)
            put("timeoutMs", timeoutMs)
            put("outputBytesCap", 65536)
            if (tty) {
                put("tty", true)
                put("size", size(rows, cols))
            }
        }
    }

    fun output(body: JsonObject?, id: String): CodexNativeCommandEvent.Output? {
        if (body?.get("processId").string() != id) return null
        val stream = body?.get("stream").string()?.takeIf { it == "stdout" || it == "stderr" } ?: return null
        val delta = body?.get("deltaBase64").string() ?: return null
        val cap = (body?.get("capReached") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return null
        return CodexNativeCommandEvent.Output(stream, delta, cap)
    }
}

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.number(): Long? = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
