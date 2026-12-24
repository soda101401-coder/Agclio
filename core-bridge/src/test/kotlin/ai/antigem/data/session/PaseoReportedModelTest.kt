package ai.antigem.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaseoReportedModelTest {
    private fun snapshot(provider: ProviderId, native: String) = SessionSnapshot(
        key = SessionKey("profile", provider, "agent"),
        nativeExt = Json.parseToJsonElement(native),
    )

    @Test fun daemonReportedSelectionSupportsNativeSessionShapes() {
        assertEquals("codex-native", snapshot(ProviderId.PASEO, """{"modelId":"codex-native"}""").paseoReportedModel())
        assertEquals("claude-native", snapshot(ProviderId.PASEO, """{"model":"claude-native"}""").paseoReportedModel())
        val config = ConfigOption("model", "model", "Model", JsonPrimitive("confirmed"))
        assertEquals("confirmed", snapshot(ProviderId.PASEO, """{"model":"older"}""")
            .copy(configOptions = listOf(config)).paseoReportedModel())
    }

    @Test fun unknownModelAndOtherProviderDoNotFabricatePaseoModel() {
        assertNull(snapshot(ProviderId.PASEO, """{}""").paseoReportedModel())
        assertNull(snapshot(ProviderId.PASEO, """{"model":null}""").paseoReportedModel())
        assertNull(snapshot(ProviderId.CODEX, """{"model":"other"}""").paseoReportedModel())
    }
}
