package ai.antigem.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class CodexNativeToolProbeTest {
    @Test fun configuredPolicyIsNotOverridden() {
        val cwd = "/project with spaces"
        val p = CodexNativeToolProbe.params(cwd)
        assertEquals(JsonPrimitive(cwd), p["cwd"])
        val argv = p["command"] as JsonArray
        assertEquals(JsonPrimitive("/bin/sh"), argv[0])
        assertEquals(JsonPrimitive(cwd), argv[4])
        assertFalse((argv[2] as JsonPrimitive).content.contains(cwd))
        for (key in listOf("sandboxPolicy", "permissionProfile", "env", "tty", "disableTimeout", "disableOutputCap")) {
            assertFalse(p.containsKey(key))
        }
        assertEquals(JsonPrimitive(8000), p["timeoutMs"])
    }

    @Test fun requiresBothStreamsAndExpectedNonzeroExit() {
        fun parse(raw: String) = CodexNativeToolProbe.parse(7, Json.parseToJsonElement(raw))
        val good = """{"exitCode":23,"stdout":"agclio-native-stdout","stderr":"agclio-native-stderr"}"""
        assertEquals(CodexNativeToolState.PASSED, parse(good).state)
        assertEquals(7L, parse(good).generation)
        assertEquals(CodexNativeToolState.EXECUTION_FAILED, parse(good.replace("23", "0")).state)
        assertEquals(CodexNativeToolState.EXECUTION_FAILED, parse(good.replace("agclio-native-stderr", "")).state)
        assertEquals(CodexNativeToolState.UNCONFIRMED, parse("""{"exitCode":23}""").state)
        assertEquals(CodexNativeToolState.UNCONFIRMED, parse(good.replace("23", "\"23\"")).state)
    }

    @Test fun distinguishesNativeErrorFromUnknownOutcome() {
        fun state(e: Throwable) = CodexNativeToolProbe.failure(3, e).state
        assertEquals(CodexNativeToolState.UNSUPPORTED, state(CodexRpcException("unknown method", -32601)))
        assertEquals(CodexNativeToolState.NATIVE_ERROR, state(CodexRpcException("sandbox error", -32000)))
        assertEquals(CodexNativeToolState.UNCONFIRMED, state(CodexRpcException("timeout", outcomeUnknown = true)))
        assertEquals(CodexNativeToolState.UNCONFIRMED, state(java.io.IOException("lost transport")))
    }
}
