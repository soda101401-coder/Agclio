package ai.antigem.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
