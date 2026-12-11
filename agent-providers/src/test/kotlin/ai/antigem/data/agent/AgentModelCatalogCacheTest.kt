package ai.antigem.data.agent

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentModelCatalogCacheTest {

    @Test
    fun roundTripsStandardModelPreservingTriStateAndLimits() {
        val model = AiModel(
            id = "anthropic/claude-sonnet-4",
            displayName = "Claude Sonnet 4",
            family = ModelFamily.CLAUDE,
            supportsThinking = true,
            description = "Anthropic · 200K context",
            isDefault = true,
            key = "anthropic/claude-sonnet-4",
            baseName = "Anthropic",
            tier = "pro",
            supportsImages = null,
            nativeMaxTokens = 200_000,
            nativeMaxOutputTokens = 16_384,
        )

        val encoded = AgentModelCatalogCache.encodeModel(model)
        val decoded = AgentModelCatalogCache.decodeModel(encoded)

        assertEquals(model, decoded)
    }

    @Test
    fun decodesLegacyCompactOpenCodeCacheEntry() {
        val legacy = Json.parseToJsonElement(
            """
            {
              "id": "openai/gpt-5",
              "name": "GPT-5",
              "family": "OPENAI",
              "desc": "OpenAI · 400K context",
              "base": "OpenAI",
              "thinking": true,
              "images": false,
              "def": false
            }
            """.trimIndent()
        ).jsonObject

        val decoded = AgentModelCatalogCache.decodeModel(
            obj = legacy,
            defaultFamily = ModelFamily.OTHER,
            defaultModelId = "openai/gpt-5",
        )

        assertEquals("openai/gpt-5", decoded?.id)
        assertEquals("GPT-5", decoded?.displayName)
        assertEquals(ModelFamily.OTHER, decoded?.family)
        assertEquals("OpenAI · 400K context", decoded?.description)
        assertEquals("OpenAI", decoded?.baseName)
        assertEquals(true, decoded?.supportsThinking)
        assertEquals(false, decoded?.supportsImages)
        assertEquals(true, decoded?.isDefault)
        assertNull(decoded?.tier)
    }
}
