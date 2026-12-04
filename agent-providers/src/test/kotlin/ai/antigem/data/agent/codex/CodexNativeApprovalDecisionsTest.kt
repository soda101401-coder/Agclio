package ai.antigem.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexNativeApprovalDecisionsTest {
    private fun request(raw: String, method: String = "item/commandExecution/requestApproval") =
        CodexPending("request", method, Json.parseToJsonElement(raw) as JsonObject, "thread", "turn", "item")

    @Test
    fun nativeCataloguePreservesExactOrderAndStructuredValues() {
        val p = request("""{"availableDecisions":["accept",{"applyNetworkPolicyAmendment":{"network_policy_amendment":{"host":"example.com","action":"deny"}}},"cancel"]}""")
        val decisions = requireNotNull(p.commandDecisions)
        assertEquals(JsonPrimitive("accept"), decisions[0])
        assertEquals(Json.parseToJsonElement("""{"applyNetworkPolicyAmendment":{"network_policy_amendment":{"host":"example.com","action":"deny"}}}"""), decisions[1])
        assertEquals(JsonPrimitive("cancel"), decisions[2])
    }

    @Test
    fun explicitEmptyCatalogueIsNotLegacyFallback() {
        assertEquals(0, request("""{"availableDecisions":[]}""").commandDecisions?.size)
        assertNull(request("{}").commandDecisions)
        assertNull(request("""{"availableDecisions":["accept"]}""", "execCommandApproval").commandDecisions)
    }
}
