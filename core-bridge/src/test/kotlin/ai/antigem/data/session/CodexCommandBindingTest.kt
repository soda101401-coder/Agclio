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

    @Test fun ownedCommandsDoNotPrepareOrRequirePrivateGeneration() = runBlocking {
        val observed = mutableListOf<Pair<String?, String?>>()
        var prepareCalls = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            httpClient = fixture { observed += it.header(AgclioSessionClient.CODEX_GENERATION_HEADER) to it.url.queryParameter("runtimeId") },
            prepareCodexCommand = { profile, action, id, params ->
                assertEquals("profile", profile)
                assertEquals("thread", id)
                assertEquals("send", action)
                prepareCalls++
                AgclioSessionClient.CodexCommandBinding(null, params, { true }, runtimeId = "app:linux:debian")
            },
        )
        client.sendTurn(key, JsonPrimitive("hello")).getOrThrow()
        client.respondApproval(key, "r8-1", result = JsonObject(emptyMap())).getOrThrow()
        client.cancelTurn(key).getOrThrow()
        client.setConfig(key, JsonObject(emptyMap())).getOrThrow()
        // An explicitly pinned native host/Team caller keeps its existing binding.
        client.cancelTurn(key, mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to "7")).getOrThrow()
        assertEquals(1, prepareCalls)
        assertEquals(listOf(null to "app:linux:debian", null to null, null to null, null to null, "7" to null), observed)
    }

    @Test fun intentScopeChangeAfterRoutingDoesNotSendTheOldTurn() = runBlocking {
        var valid = true
        var sends = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            requestAuthorizer = { request -> valid = false; request },
            httpClient = fixture { sends++ },
            prepareCodexCommand = { _, _, _, params ->
                AgclioSessionClient.CodexCommandBinding(null, params, { valid })
            },
        )
        val error = client.sendTurn(key, JsonPrimitive("hello")).exceptionOrNull() as SessionCommandFailure
        assertEquals("notDispatched", error.outcome)
        assertEquals(0, sends)
    }

    @Test fun cancellingOwnedSessionUsesCallerGuardWithoutPrepare() = runBlocking {
        var valid = true
        var sends = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            requestAuthorizer = { request -> valid = false; request },
            httpClient = fixture { sends++ },
            prepareCodexCommand = { _, _, _, _ -> error("cancel must not prepare") },
        )
        val result = client.cancelTurn(key, mayDispatch = { valid })
        assertEquals("notDispatched", (result.exceptionOrNull() as SessionCommandFailure).outcome)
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
