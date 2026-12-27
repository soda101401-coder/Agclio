package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ModelBoundDraftControlsTest {
    @Test fun modelSwitchReprojectsOnlyItsAdvertisedEffortAndSpeed() {
        val models = Json.parseToJsonElement("""[
          {"id":"one","native":{"isDefault":true,"supportedReasoningEfforts":[{"reasoningEffort":"low"}]}},
          {"id":"two","native":{"supportedReasoningEfforts":[{"reasoningEffort":"high"}]}}]""").jsonArray
        val catalog = ProviderControlCatalog(ProviderId.CODEX, listOf(
            ConfigOption("model", "model", "Model", JsonPrimitive("one"), models),
            ConfigOption("effort", "thought_level", "Reasoning Effort", JsonPrimitive("low"), listOf(JsonPrimitive("low"))),
        ), Json.parseToJsonElement("""{"serviceTiersByModel":{"one":[{"id":"fast"}],"two":[{"id":"default"}]}}""").jsonObject)
        val projected = projectModelBoundDraftControls(catalog, "two").associateBy { it.id }
        assertEquals(listOf(JsonPrimitive("high")), projected.getValue("effort").choices)
        assertEquals(JsonPrimitive("default"), projected.getValue("serviceTier").choices[0].jsonObject["id"])
        assertFalse(projectModelBoundDraftControls(catalog, "missing").any { it.id == "effort" })
    }
    @Test fun liveCatalogPinsGenerationAndDormantCatalogDisablesWake() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body("""{"success":true,"profile":"work","catalog":{"provider":"codex"},"source":"atRestCached"}""".toResponseBody())
                .build()
        }.build()
        val client = AgclioSessionClient({"http://localhost"}, httpClient = http)
        client.providerControls("work", ProviderId.CODEX, runtimeId = "rt1",
            extraHeaders = mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to "7")).getOrThrow()
        client.providerControls("work", ProviderId.CODEX, runtimeId = "rt1",
            allowWake = false, cacheOnly = true).getOrThrow()
        assertEquals(2, requests.size)
        val active = requests[0]
        val asleep = requests[1]
        for (request in requests) {
            assertEquals("work", request.url.queryParameter("profile"))
            assertEquals("rt1", request.url.queryParameter("runtimeId"))
        }
        assertNull(active.url.queryParameter("wake"))
        assertEquals("7", active.header(AgclioSessionClient.CODEX_GENERATION_HEADER))
        assertNull(active.url.queryParameter("cacheOnly"))
        assertEquals("true", asleep.url.queryParameter("cacheOnly"))
        assertEquals("false", asleep.url.queryParameter("wake"))
    }
}
