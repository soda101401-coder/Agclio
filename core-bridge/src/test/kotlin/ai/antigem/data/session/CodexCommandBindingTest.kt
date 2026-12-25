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

    @Test fun createAndResumeUseGenericTeamIntentAndAuthoritativeReceipt() = runBlocking {
        val commands = mutableListOf<String>()
        val enrolled = mutableListOf<String?>()
        val created = mutableListOf<String>()
        val promotedOwners = mutableListOf<String?>()
        val reply = """{"success":true,"snapshot":{"key":{"profile":"profile","provider":"codex","conversationId":"thread"},"nativeExt":{"codexOwner":{"runtimeId":"app:linux:debian","generation":9},"codexTeamRoot":{"actor":"actor","generation":9}}}}"""
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            httpClient = fixture(reply) {
                assertEquals(null, it.header(AgclioSessionClient.CODEX_GENERATION_HEADER))
                assertEquals("app:linux:debian", it.url.queryParameter("runtimeId"))
            },
            prepareCodexCommand = { _, command, _, params ->
                commands += command
                AgclioSessionClient.CodexCommandBinding(null,
                    JsonObject(params + ("agclioTeamActor" to JsonPrimitive("actor"))), { true },
                    onCreated = { created += it },
                    onCreatedReceipt = { snapshot -> promotedOwners +=
                        ((snapshot["nativeExt"] as? JsonObject)?.get("codexOwner") as? JsonObject)
                            ?.get("generation").let { (it as? JsonPrimitive)?.content }
                    },
                    finishTeamEnrollment = { snapshot ->
                        if (command == "create") assertEquals(emptyList<String>(),created)
                        enrolled += ((snapshot?.get("nativeExt") as? JsonObject)?.get("codexTeamRoot") as? JsonObject)
                            ?.get("actor").let { (it as? JsonPrimitive)?.content }
                    }, runtimeId = "app:linux:debian")
            },
        )
        client.createSession("profile", ProviderId.CODEX, JsonObject(emptyMap())).getOrThrow()
        client.resumeSession(key).getOrThrow()
        assertEquals(listOf("create","resume"),commands)
        assertEquals(listOf("thread"),created)
        assertEquals(listOf("9"),promotedOwners)
        assertEquals(listOf("actor","actor"),enrolled)
    }

    @Test fun rejectedLaunchAlwaysReleasesPendingTeamActor() = runBlocking {
        var finished = false
        var sends = 0
        val client = AgclioSessionClient(
            baseUrlProvider = { "https://bridge.invalid" },
            httpClient = fixture { sends++ },
            prepareCodexCommand = { _, _, _, params ->
                AgclioSessionClient.CodexCommandBinding(null,params,{false},
                    finishTeamEnrollment = { snapshot -> assertEquals(null,snapshot); finished = true },
                    runtimeId = "app:linux:debian")
            },
        )
        val err = client.createSession("profile",ProviderId.CODEX,JsonObject(emptyMap())).exceptionOrNull() as SessionCommandFailure
        assertEquals("notDispatched",err.outcome)
        assertEquals(0,sends)
        assertEquals(true,finished)
    }

    @Test fun changedRuntimeIntentAlsoReleasesPendingActorBeforeDispatch() = runBlocking {
        var finished = false
        val client = AgclioSessionClient(baseUrlProvider = { "https://bridge.invalid" },
            httpClient = fixture { error("must not dispatch in a changed runtime") },
            prepareCodexCommand = { _, _, _, params ->
                AgclioSessionClient.CodexCommandBinding(null, params, { true }, runtimeId = "app:linux:debian",
                    finishTeamEnrollment = { snapshot -> assertEquals(null, snapshot); finished = true })
            })
        val err = client.createSession("profile",ProviderId.CODEX,JsonObject(emptyMap()),
            runtimeId = "app:linux:ubuntu").exceptionOrNull() as SessionCommandFailure
        assertEquals("notDispatched",err.outcome)
        assertEquals(true,finished)
    }

    @Test fun lateCreateReceiptIsOnlyForActorRetirementNotDraftPromotion() = runBlocking {
        var current = true
        var promoted = false
        var retired: String? = null
        val reply = """{"success":true,"snapshot":{"key":{"profile":"profile","provider":"codex","conversationId":"thread"},"nativeExt":{"codexOwner":{"runtimeId":"app:linux:debian","generation":9},"codexTeamRoot":{"actor":"actor","generation":9}}}}"""
        val client = AgclioSessionClient(baseUrlProvider = { "https://bridge.invalid" },
            httpClient = fixture(reply) { current = false },
            prepareCodexCommand = { _, _, _, params ->
                AgclioSessionClient.CodexCommandBinding(null, params, { current }, onCreated = { promoted = true },
                    finishTeamEnrollment = { snapshot -> retired =
                        ((snapshot?.get("nativeExt") as? JsonObject)?.get("codexTeamRoot") as? JsonObject)
                            ?.get("actor").let { (it as? JsonPrimitive)?.content }
                    }, runtimeId = "app:linux:debian")
            })
        client.createSession("profile",ProviderId.CODEX,JsonObject(emptyMap())).getOrThrow()
        assertEquals(false,promoted)
        assertEquals("actor",retired)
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

    private fun fixture(response: String = """{"success":true,"result":null}""", observe: (okhttp3.Request) -> Unit) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            observe(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(response.toResponseBody()).build()
        }
        .build()
}
