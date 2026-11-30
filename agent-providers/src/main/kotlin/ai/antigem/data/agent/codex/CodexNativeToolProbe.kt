package ai.antigem.data.agent.codex

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

enum class CodexNativeToolState {
    PASSED, EXECUTION_FAILED, UNSUPPORTED, NATIVE_ERROR, UNCONFIRMED
}

/** Evidence for one App Server generation; not a claim of filesystem or network isolation. */
data class CodexNativeToolReport(
    val generation: Long,
    val state: CodexNativeToolState,
    val exitCode: Int? = null,
    val stdout: String? = null,
    val stderr: String? = null,
    val rpcCode: Int? = null,
    val diagnostic: String? = null
)

internal object CodexNativeToolProbe {
    const val RPC_TIMEOUT_MS = 20_000L
    private const val COMMAND_TIMEOUT_MS = 8_000
    private const val OUTPUT_CAP = 4096
    private const val STDOUT = "agclio-native-stdout"
    private const val STDERR = "agclio-native-stderr"
    private const val EXPECTED_EXIT = 23

    /** Official buffered command/exec contract. Omit sandboxPolicy and permissionProfile
     * to retain the configured server policy. No caller-supplied shell command or env. */
    internal fun params(cwd: String): JsonObject {
        require(cwd.startsWith("/") && '\u0000' !in cwd)
        val script = """expected="${'$'}(cd "${'$'}1" && pwd -P)" || exit 2; test "${'$'}(pwd -P)" = "${'$'}expected" || exit 3; printf '%s' '$STDOUT' | cat || exit 4; printf '%s' '$STDERR' >&2; exit $EXPECTED_EXIT"""
        return buildJsonObject {
            put("command", JsonArray(listOf("/bin/sh", "-c", script, "agclio-native-probe", cwd).map(::JsonPrimitive)))
            put("cwd", cwd)
            put("timeoutMs", COMMAND_TIMEOUT_MS)
            put("outputBytesCap", OUTPUT_CAP)
        }
    }

    internal fun parse(generation: Long, response: JsonElement): CodexNativeToolReport {
        val obj = response as? JsonObject
        val code = (obj?.get("exitCode") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val stdout = (obj?.get("stdout") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val stderr = (obj?.get("stderr") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (code == null || stdout == null || stderr == null) {
            return CodexNativeToolReport(generation, CodexNativeToolState.UNCONFIRMED,
                diagnostic = "Incomplete native command/exec response")
        }
        val state = if (code == EXPECTED_EXIT && stdout == STDOUT && stderr == STDERR)
            CodexNativeToolState.PASSED else CodexNativeToolState.EXECUTION_FAILED
        return CodexNativeToolReport(generation, state, code, stdout, stderr)
    }

    internal fun failure(generation: Long, error: Throwable): CodexNativeToolReport {
        val rpc = error as? CodexRpcException
        val state = when {
            rpc == null || rpc.outcomeUnknown || rpc.unavailable -> CodexNativeToolState.UNCONFIRMED
            rpc.code == -32601 -> CodexNativeToolState.UNSUPPORTED
            rpc.code != null -> CodexNativeToolState.NATIVE_ERROR
            else -> CodexNativeToolState.UNCONFIRMED
        }
        return CodexNativeToolReport(generation, state, rpcCode = rpc?.code,
            diagnostic = rpc?.message ?: error.javaClass.simpleName)
    }
}
