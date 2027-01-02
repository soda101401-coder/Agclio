package com.agclio.data.session
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ModelCapabilityContinuityTest {
    private val a=JsonPrimitive("a")
    private val b=JsonPrimitive("b")
    private val low=JsonPrimitive("low")
    private val high=JsonPrimitive("high")
    private val model=ConfigOption("model","model","Model",a,listOf(
        buildJsonObject{put("id","a")},buildJsonObject{put("id","b")}))
    private val observed=ConfigOption("effort","thought_level","Effort",low,listOf(low))

    @Test fun modelSwitchDropsPreviousModelBoundEffortWhenNextModelDoesNotOfferIt() {
        val catalog=ProviderControlCatalog(ProviderId.CODEX,listOf(model,observed),
            modelBoundControls=mapOf("a" to listOf(observed)),
            modelControlMeta=mapOf("a" to ModelControlMeta(true),"b" to ModelControlMeta(true)))
        assertEquals(listOf(low),projectModelBoundDraftControls(catalog,"a").single{it.id=="effort"}.choices)
        assertTrue(projectModelBoundDraftControls(catalog,"b").none{it.id=="effort"})
    }

    @Test fun structuredWireMatchesSelectedModelAndNoDraftValueLeaksIntoLiveSession() {
        val catalog=SessionRuntimeJson.decodeFromString<ProviderControlCatalog>("""{
          "provider":"codex","configOptions":[
            {"id":"model","category":"model","label":"Model","value":"a","choices":[{"id":"a"},{"id":"b"}]},
            {"id":"effort","category":"thought_level","label":"Effort","value":"low","choices":["low"]}],
          "modelBoundControls":{"a":[{"id":"effort","category":"thought_level","label":"Effort","value":"low","choices":["low"]}],
            "b":[{"id":"effort","category":"thought_level","label":"Effort","value":"high","choices":["high"]}]},
          "modelControlMeta":{"a":{"effortsKnown":true},"b":{"effortsKnown":true}}}""")
        val draft=projectModelBoundDraftControls(catalog,"b").single{it.id=="effort"}
        assertEquals(listOf(high),draft.choices)
        assertEquals(high,draft.value)
        val live=projectModelBoundDraftControls(catalog,"b",draftDefaults=false).single{it.id=="effort"}
        assertEquals(JsonNull,live.value)
        assertEquals(listOf(high),live.choices)
    }
}
