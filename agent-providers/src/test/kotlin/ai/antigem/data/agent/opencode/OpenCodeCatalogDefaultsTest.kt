package ai.antigem.data.agent.opencode

import ai.antigem.data.session.ConfigOption
import ai.antigem.data.session.ProviderControlCatalog
import ai.antigem.data.session.ProviderId
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeCatalogDefaultsTest {
    @Test fun retainsScopedRustDefaultsInsteadOfSynthesizingLocalPreferences() {
        val model = ConfigOption("model", "model", "Model", JsonPrimitive("provider/model"), listOf(
            buildJsonObject { put("id", "provider/model"); put("label", "Model") }
        ))
        val agent = ConfigOption("agent", "mode", "Agent", JsonPrimitive("plan"))
        val permission = ConfigOption("permission", "permission", "Permission", JsonPrimitive("ask"))
        val native = ProviderControlCatalog(ProviderId.OPENCODE, listOf(model, agent, permission))
        val view = readOpenCodeCatalog(native)
        assertEquals(native, view.native)
        assertEquals(JsonPrimitive("plan"), view.native?.configOptions?.first { it.id == "agent" }?.value)
        assertEquals(JsonPrimitive("ask"), view.native?.configOptions?.first { it.id == "permission" }?.value)
    }
}
