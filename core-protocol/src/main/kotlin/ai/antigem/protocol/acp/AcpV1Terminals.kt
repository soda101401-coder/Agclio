package ai.antigem.protocol.acp

import java.io.Closeable
import kotlinx.serialization.json.*

/** ACP v1 only. V2 removes client-side terminal execution.
 * Implementations must bind session roots and enforce their own command/argv/env
 * authorization. Agent-side permission messages do not authorize this handler. */
interface AcpV1TerminalHandler : Closeable {
    suspend fun create(request: AcpTerminalCreate): String
    suspend fun output(sessionId: String, terminalId: String): AcpTerminalOutput
    suspend fun waitForExit(sessionId: String, terminalId: String): AcpTerminalExit
    suspend fun kill(sessionId: String, terminalId: String)
    suspend fun release(sessionId: String, terminalId: String)
    /** Initiate cleanup of all unreleased references; must not block the reader. */
    override fun close()
}

data class AcpTerminalCreate(
    val sessionId: String,
    val command: String,
    val args: List<String>,
    val environment: Map<String, String>,
    val cwd: String?,
    val outputByteLimit: Long?
)

data class AcpTerminalExit(val exitCode: Int? = null, val signal: String? = null) {
    internal fun json() = buildJsonObject {
        put("exitCode", exitCode?.let(::JsonPrimitive) ?: JsonNull)
        put("signal", signal?.let(::JsonPrimitive) ?: JsonNull)
    }
}

data class AcpTerminalOutput(val output: String, val truncated: Boolean, val exitStatus: AcpTerminalExit? = null)

/** Use safe, fixed public errors; do not return command text, secrets or stack traces. */
class AcpTerminalRequestException(val code: Int, message: String) : Exception(message)

internal object AcpV1Terminals {
    val methods = setOf("terminal/create", "terminal/output", "terminal/wait_for_exit",
        "terminal/kill", "terminal/release")
    private fun invalid(): Nothing = throw AcpTerminalRequestException(-32602, "Invalid terminal parameters")
    private fun JsonElement?.string(): String? = (this as? JsonPrimitive)
        ?.takeIf { it.isString }?.content
    private fun JsonObject.requiredString(key: String): String =
        this[key].string()?.takeIf { it.isNotBlank() && '\u0000' !in it } ?: invalid()
    private fun JsonObject.optionalArray(key: String): JsonArray = when (val value = this[key]) {
        null, JsonNull -> JsonArray(emptyList())
        is JsonArray -> value
        else -> invalid()
    }

    private fun create(sessionId: String, params: JsonObject): AcpTerminalCreate {
        val args = params.optionalArray("args").map { it.string()?.takeIf { arg -> '\u0000' !in arg } ?: invalid() }
        val env = linkedMapOf<String, String>()
        for (entry in params.optionalArray("env")) {
            val obj = entry as? JsonObject ?: invalid()
            val name = obj.requiredString("name")
            val value = obj["value"].string()?.takeIf { '\u0000' !in it } ?: invalid()
            if (!name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) || env.put(name, value) != null) invalid()
        }
        val cwd = when (val value = params["cwd"]) {
            null, JsonNull -> null
            else -> value.string()?.takeIf { it.startsWith("/") && '\u0000' !in it } ?: invalid()
        }
        val limit = when (val value = params["outputByteLimit"]) {
            null, JsonNull -> null
            else -> (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                ?.takeIf { it >= 0 } ?: invalid()
        }
        return AcpTerminalCreate(sessionId, params.requiredString("command"), args, env, cwd, limit)
    }

    suspend fun dispatch(handler: AcpV1TerminalHandler, method: String, request: JsonObject): JsonObject {
        val params = request["params"] as? JsonObject ?: invalid()
        val session = params.requiredString("sessionId")
        if (method == "terminal/create") {
            val terminal = handler.create(create(session, params))
            check(terminal.isNotBlank())
            return buildJsonObject { put("terminalId", terminal) }
        }
        val terminal = params.requiredString("terminalId")
        return when (method) {
            "terminal/output" -> {
                val result = handler.output(session, terminal)
                buildJsonObject {
                    put("output", result.output)
                    put("truncated", result.truncated)
                    result.exitStatus?.let { put("exitStatus", it.json()) }
                }
            }
            "terminal/wait_for_exit" -> handler.waitForExit(session, terminal).json()
            "terminal/kill" -> { handler.kill(session, terminal); buildJsonObject {} }
            "terminal/release" -> { handler.release(session, terminal); buildJsonObject {} }
            else -> throw AcpTerminalRequestException(-32601, "Method not supported")
        }
    }
}
