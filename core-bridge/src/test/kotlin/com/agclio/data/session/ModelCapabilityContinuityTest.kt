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
    @Test fun legacyUnknownCannotEraseKnownExactModelEffort() {
        val old=ProviderControlCatalog(ProviderId.CODEX,listOf(model,observed))
        assertEquals(listOf(low),projectModelBoundDraftControls(old,"a").single{it.id=="effort"}.choices)
        assertTrue(projectModelBoundDraftControls(old,"b").none{it.id=="effort"})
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
    @Test fun unknownKeepsVerifiedStructureButExplicitUnsupportedRemovesIt() {
        val prior=ProviderControlCatalog(ProviderId.CODEX,listOf(model,observed),
            modelBoundControls=mapOf("a" to listOf(observed)),modelControlMeta=mapOf("a" to ModelControlMeta(true)))
        val unknown=ProviderControlCatalog(ProviderId.CODEX,listOf(model),
            modelControlMeta=mapOf("a" to ModelControlMeta(false)))
        val stable=unknown.retainKnownModelStructure(prior,"a")
        val live=projectModelBoundDraftControls(stable,"a",draftDefaults=false).single{it.id=="effort"}
        assertEquals(listOf(low),live.choices)
        assertEquals(JsonNull,live.value)
        val removed=unknown.copy(modelControlMeta=mapOf("a" to ModelControlMeta(true))).retainKnownModelStructure(prior,"a")
        assertTrue(removed.explicitlyUnsupportedControl("a","effort"))
        assertTrue(projectModelBoundDraftControls(removed,"a",draftDefaults=false).none{it.id=="effort"})
    }
}
