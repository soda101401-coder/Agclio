package ai.antigem.data.agent.codex

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexServiceTierSelectionTest {
    private val choices = listOf("default", "priority", "flex")

    @Test fun knownUnsetFollowsCatalogDefault() {
        assertEquals("default", codexQuickTier(JsonNull, "default", choices))
        assertEquals("priority", codexQuickTier(JsonNull, "priority", choices))
    }

    @Test fun explicitTierWinsOverCatalog() {
        assertEquals("default", codexQuickTier(JsonPrimitive("default"), "priority", choices))
        assertEquals("flex", codexQuickTier(JsonPrimitive("flex"), "default", choices))
    }

    @Test fun fastAliasesUseAdvertisedWireId() {
        assertEquals("priority", codexQuickTier(JsonPrimitive("fast"), "default", choices))
        assertEquals("fast", codexQuickTier(JsonPrimitive("priority"), "default", listOf("default", "fast")))
    }

    @Test fun missingReadbackAndUnmatchedTiersAreNotStandard() {
        assertNull(codexQuickTier(null, "default", choices))
        assertNull(codexQuickTier(JsonNull, null, choices))
        assertNull(codexQuickTier(JsonPrimitive("auto"), "default", choices))
        assertNull(codexQuickTier(JsonPrimitive("priority"), "default", listOf("default")))
    }
}
