package ai.antigem.data.agent.acp

import ai.antigem.protocol.acp.AcpInitialConfigValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpDraftModelsTest {
    private val provider = AcpProvider("codex", "Codex", listOf("codex-acp"))
    private val origin = AcpDraftModelOrigin("chat", provider, "profile", "ubuntu", 7, "volume:4", "/workspace", "/work")
    private val request = AcpDraftModelRequest(origin, "account", AcpInitialConfigValue("model", JsonPrimitive("selected")))

    @Test fun explicitModelCannotEscapeItsOwner() {
        assertTrue(request.matches(origin, "account"))
        assertFalse(request.matches(origin.copy(conversationId = "other"), "account"))
        assertFalse(request.matches(origin.copy(provider = provider.copy(command = listOf("other-cli"))), "account"))
        assertFalse(request.matches(origin.copy(profile = "other"), "account"))
        assertFalse(request.matches(origin.copy(runtimeId = "debian"), "account"))
        assertFalse(request.matches(origin.copy(executorGeneration = 8), "account"))
        assertFalse(request.matches(origin.copy(rootfsIdentity = "volume:5"), "account"))
        assertFalse(request.matches(origin.copy(workspace = "/other-workspace"), "account"))
        assertFalse(request.matches(origin.copy(directory = "/different"), "account"))
        assertFalse(request.matches(origin, "different-account"))
        assertFalse(request.matches(origin, null))
    }

    @Test fun onlyExactReportedValueConfirmsStartupSelection() {
        fun check(value: String) = request.confirmedBy(Json.parseToJsonElement(value).jsonObject)
        assertTrue(check("""{"configOptions":[{"id":"model","type":"select","currentValue":"selected"}]}"""))
        assertFalse(check("""{"configOptions":[{"id":"model","type":"select","currentValue":"default"}]}"""))
        assertFalse(check("""{"configOptions":[{"id":"different","type":"select","currentValue":"selected"}]}"""))
        assertFalse(check("""{"configOptions":[{"id":"model","type":"boolean","currentValue":"selected"}]}"""))
        assertFalse(check("""{"configOptions":[{"id":"model","currentValue":"selected"},{"id":"model","currentValue":"other"}]}"""))
        assertFalse(check("""{"models":{"currentModelId":"selected"}}"""))
    }
}
