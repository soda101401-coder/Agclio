package ai.antigem.data.agent.codex

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeExecutionHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Transport for the native Cloud Thread provider. Authentication and binary
 * provisioning are supplied by their existing owners. Do not log request or
 * response bodies, or send credentials through argv or environment variables.
 */
class NativeCodexCloudClient(
    private val runtime: RuntimeEnvironment,
    private val executable: String,
    private val environment: Map<String, String> = emptyMap(),
) {
    init {
        require(File(executable).isAbsolute) { "Cloud helper requires an absolute executable path" }
    }

    /**
     * The caller supplies a current, account-bound Codex credential per call.
     * A separate attach process may coexist with send/interrupt operations.
     * Cancelling attach detaches only; it does not interrupt the cloud turn.
     */
    fun exchange(operation: JsonObject, credentials: JsonObject? = null, expectedAccountId: String? = null): Flow<JsonObject> = callbackFlow {
        val active = AtomicReference<RuntimeExecutionHandle?>(null)
        val worker = launch(Dispatchers.IO) {
            var handle: RuntimeExecutionHandle? = null
            try {
                val request = buildJsonObject {
                    put("operation", operation)
                    if (credentials != null) put("credentials", credentials)
                    if (expectedAccountId != null) put("expected_account_id", expectedAccountId)
                }.toString().toByteArray(Charsets.UTF_8)
                try {
                    require(request.size <= 1024 * 1024) { "Cloud request exceeds protocol limit" }
                    val execution = runtime.startStdioProcess(
                        listOf(executable), runtime.homePath, overrides = environment, redirectErrorStream = false
                    )
                    handle = execution
                    active.set(execution)
                    // Cancellation may race the process launch; never start blocking IO after it.
                    ensureActive()
                    // Drain stderr without collecting or logging provider diagnostics.
                    val stderr = launch(Dispatchers.IO) {
                        execution.process.errorStream.use { input ->
                            val buffer = ByteArray(4096)
                            while (input.read(buffer) >= 0) Unit
                        }
                    }
                    execution.process.outputStream.use { it.write(request) }
                    var terminal = false
                    execution.process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (terminal) throw IOException("Unexpected cloud response after terminal frame")
                            val frame = Json.parseToJsonElement(line) as? JsonObject
                                ?: throw IOException("Invalid cloud response")
                            val type = (frame["type"] as? JsonPrimitive)?.content
                            when (type) {
                                "attached", "event" -> send(frame)
                                "result", "error" -> {
                                    terminal = true
                                    send(frame)
                                }
                                else -> throw IOException("Unsupported cloud response")
                            }
                        }
                    }
                    if (execution.process.waitFor() != 0 || !terminal)
                        throw IOException("Cloud helper disconnected")
                    stderr.join()
                    close()
                } finally {
                    request.fill(0)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Never include parser diagnostics: they may contain response data.
                close(IOException("Cloud helper transport failed; reconcile mutations before retry"))
            } finally {
                active.compareAndSet(handle, null)
                handle?.terminateTree()
            }
        }
        awaitClose {
            active.getAndSet(null)?.terminateTree()
            worker.cancel()
        }
    }

    suspend fun call(operation: JsonObject, credentials: JsonObject? = null, expectedAccountId: String? = null): JsonObject {
        val frame = exchange(operation, credentials, expectedAccountId).single()
        if ((frame["type"] as? JsonPrimitive)?.content != "result")
            throw CloudFailure((frame["code"] as? JsonPrimitive)?.content ?: "unknown_error")
        return frame
    }

    class CloudFailure(val code: String) : IOException("Cloud operation failed")

    suspend fun health(): JsonObject = call(buildJsonObject { put("type", "health") })
}
