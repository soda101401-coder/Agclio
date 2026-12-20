package ai.antigem.ui.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DshModelSettingsCodecTest {
    private val models = Json.parseToJsonElement(
        """[
            {"id":"first","name":"First","contextWindow":128000,"maxTokens":4096,
                "input":["text"],"reasoningEfforts":{"off":null,"high":"high"},
                "compat":{"supportsDeveloperRole":false}},
            {"id":"second","input":["text","image"],"reasoningEfforts":false}
        ]"""
    ).jsonArray

    @Test fun preservesNativeFieldsOnEditedAndUntouchedRows() {
        val (first, second) = parseModelRows(models)
        val encoded = encodeModelRows(listOf(first.copy(maxTokens = "8192"), second))

        assertEquals(
            models[0].jsonObject + ("maxTokens" to Json.parseToJsonElement("8192")),
            encoded[0].jsonObject
        )
        assertEquals(models[1], encoded[1])
    }

    @Test fun addingAndRemovingRowsDoesNotRewriteOtherRows() {
        val second = parseModelRows(models)[1]
        val encoded = encodeModelRows(listOf(second, ModelRowDraft(id = "new")))

        assertEquals(models[1], encoded[0])
        assertEquals(Json.parseToJsonElement("""{"id":"new"}"""), encoded[1])
    }

    @Test fun clearingFormFieldsPreservesUneditedNativeValues() {
        val first = parseModelRows(models)[0]
        val encoded = encodeModelRows(listOf(first.copy(name = "", contextWindow = "", maxTokens = "")))

        assertEquals(
            models[0].jsonObject - setOf("name", "contextWindow", "maxTokens"),
            encoded[0].jsonObject
        )
    }

    @Test fun explicitlyDisablingImagesKeepsTextAndOtherNativeFields() {
        val second = parseModelRows(models)[1]
        val encoded = encodeModelRows(listOf(second.copy(supportsImages = false)))

        assertEquals(
            models[1].jsonObject + ("input" to Json.parseToJsonElement("""["text"]""")),
            encoded[0].jsonObject
        )
    }
}
