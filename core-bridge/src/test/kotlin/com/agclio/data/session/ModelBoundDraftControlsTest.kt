package com.agclio.data.session

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ModelBoundDraftControlsTest {
    @Test fun agyCatalogKeyResolvesToNativeModelIdForDraftAndSession() {
        val entries = Json.parseToJsonElement("""[
            {"id":"M1","catalogKey":"neon-high","native":{"baseName":"Neon","tier":"High","supportsThinking":true}},
            {"id":"M2","catalogKey":"neon-low","native":{"baseName":"Neon","tier":"Low","supportsThinking":true}}]""").jsonArray
        val model = ConfigOption("model", "model", "Model", JsonPrimitive("neon-high"), entries)
        val cachedThinking = ConfigOption("thinking", "reasoning", "Thinking", JsonPrimitive(false),
            listOf(JsonPrimitive(true), JsonPrimitive(false)), controlType = "boolean")
        val catalog = ProviderControlCatalog(
            ProviderId.AGY,
            listOf(model, cachedThinking),
            modelBoundControls = mapOf("M1" to listOf(cachedThinking)),
        )
        assertEquals("M1", model.toAgentControl().selectedId)
        assertEquals("Low", model.toAgentControl().choices.last().modelVariant?.tier)
        val draft = projectModelBoundDraftControls(catalog, "").associateBy { it.id }
        assertEquals(JsonPrimitive("M1"), draft.getValue("model").value)
        assertFalse("thinking" in draft)
        assertEquals(JsonPrimitive("M2"), model.nativeComposerChoiceValue("M2"))
        assertFalse(projectModelBoundDraftControls(catalog, "missing").any { it.id == "thinking" })
        assertEquals(setOf("thinking"), catalog.explicitlyUnsupportedControlIds("M1"))
    }

    @Test fun modelSwitchReprojectsOnlyItsAdvertisedEffortAndSpeed() {
        val models = Json.parseToJsonElement("""[
          {"id":"one","native":{"isDefault":true}},
          {"id":"two","native":{}}]""").jsonArray
        val catalog = ProviderControlCatalog(
            provider = ProviderId.CODEX,
            configOptions = listOf(
                ConfigOption("model", "model", "Model", JsonPrimitive("one"), models),
                ConfigOption("effort", "thought_level", "Reasoning Effort", JsonPrimitive("low"), listOf(JsonPrimitive("low"))),
            ),
            modelBoundControls = mapOf(
                "one" to listOf(
                    ConfigOption("effort", "thought_level", "Reasoning Effort", JsonPrimitive("low"), listOf(JsonPrimitive("low"))),
                    ConfigOption("serviceTier", "speed", "Speed", JsonNull, listOf(Json.parseToJsonElement("""{"id":"fast"}"""))),
                ),
                "two" to listOf(
                    ConfigOption("effort", "thought_level", "Reasoning Effort", JsonPrimitive("high"), listOf(JsonPrimitive("high"))),
                    ConfigOption("serviceTier", "speed", "Speed", JsonNull, listOf(Json.parseToJsonElement("""{"id":"default"}"""))),
                ),
            ),
        )
        val projected = projectModelBoundDraftControls(catalog, "two").associateBy { it.id }
        assertEquals(listOf(JsonPrimitive("high")), projected.getValue("effort").choices)
        assertEquals(JsonPrimitive("default"), projected.getValue("serviceTier").choices[0].jsonObject["id"])
        assertFalse(projectModelBoundDraftControls(catalog, "missing").any { it.id == "effort" })
    }
    @Test fun modelSwitchFallsBackToMetaDefaultWhenStructuredValueIsJsonNull() {
        val models = Json.parseToJsonElement("""[{"id":"one"},{"id":"two"}]""").jsonArray
        val catalog = ProviderControlCatalog(
            provider = ProviderId.CODEX,
            configOptions = listOf(
                ConfigOption("model", "model", "Model", JsonPrimitive("one"), models),
                ConfigOption("effort", "thought_level", "Reasoning Effort", JsonPrimitive("low"), listOf(JsonPrimitive("low"), JsonPrimitive("high"))),
            ),
            modelBoundControls = mapOf(
                "two" to listOf(ConfigOption("effort", "thought_level", "Reasoning Effort", JsonNull,
                    listOf(JsonPrimitive("low"), JsonPrimitive("medium"), JsonPrimitive("high")))),
            ),
            modelControlMeta = mapOf(
                "two" to ModelControlMeta(effortsKnown = true, defaultEffort = "medium"),
            ),
        )
        val projected = projectModelBoundDraftControls(catalog, "two").associateBy { it.id }
        assertEquals(JsonPrimitive("medium"), projected.getValue("effort").value)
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

    @Test fun rustSessionOptionReceiptNeverCrossesControlBasisEpochOrFutureRevision() {
        val observed = ProviderControlCatalogResponse(true, "work", ProviderControlCatalog(ProviderId.DSH), "native",
            snapshotEpoch = 4, snapshotRevision = 12, sessionOptions = emptyList())
        assertEquals(true, observed.canUseSessionOptions(4, 12, true))
        assertEquals(true, observed.canUseSessionOptions(4, 99, true))
        assertFalse(observed.canUseSessionOptions(4, 11, true))
        assertFalse(observed.canUseSessionOptions(5, 99, true))
        assertFalse(observed.canUseSessionOptions(4, 99, false))
        assertFalse(observed.copy(sessionOptions = null).canUseSessionOptions(4, 99, true))
    }
}
