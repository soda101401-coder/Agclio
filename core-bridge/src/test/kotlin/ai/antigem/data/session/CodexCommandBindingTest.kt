package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexCommandBindingTest {
    private val key = SessionKey("profile", ProviderId.CODEX, "thread")

    @Test fun v2CommandsUseTheAdmittedGenerationOnce() = runBlocking {
        val observed = mutableListOf<String?>()
        var prepareCalls = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            httpClient = fixture { observed += it.header(AgclioSessionClient.CODEX_GENERATION_HEADER) },
            prepareCodexCommand = { profile, action, id, params ->
                assertEquals("profile", profile)
                assertEquals("thread", id)
                assertEquals(if (prepareCalls == 0) "send" else "approve", action)
                prepareCalls++
                AgclioSessionClient.CodexCommandBinding(8, params, { true })
            },
        )
        client.sendTurn(key, JsonPrimitive("hello")).getOrThrow()
        client.respondApproval(key, "r8-1", result = JsonObject(emptyMap())).getOrThrow()
        client.cancelTurn(key, mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to "7")).getOrThrow()
        assertEquals(2, prepareCalls)
        assertEquals(listOf("8", "8", "7"), observed)
    }

    @Test fun authorityChangeAfterRoutingDoesNotSendTheOldCommand() = runBlocking {
        var valid = true
        var sends = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            requestAuthorizer = { request -> valid = false; request },
            httpClient = fixture { sends++ },
            prepareCodexCommand = { _, _, _, params ->
                AgclioSessionClient.CodexCommandBinding(8, params, { valid })
            },
        )
        val error = client.cancelTurn(key).exceptionOrNull() as SessionCommandFailure
        assertEquals("notDispatched", error.outcome)
        assertEquals(0, sends)
    }

    @Test fun historyCancelChecksItsProfileAfterAuthorization() = runBlocking {
        var profile = "A"
        var sends = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            requestAuthorizer = { request -> profile = "B"; request },
            httpClient = fixture { sends++ },
        )
        val key = SessionKey("A", ProviderId.AGY, "same-id")
        val error = client.cancelTurn(key, mayDispatch = { profile == key.profile }).exceptionOrNull() as SessionCommandFailure
        assertEquals("notDispatched", error.outcome)
        assertEquals(0, sends)
    }

    private fun fixture(observe: (okhttp3.Request) -> Unit) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            observe(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body("""{"success":true,"result":null}""".toResponseBody()).build()
        }
        .build()
}
