package ai.antigem.data.agent.extensions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidAcpTransportTest {
    private val runtime = "fixture-runtime"
    private val assignment = setOf(genericAcpAssignment(runtime))
    private val phone = SharedMcpDefinition("android", url = "http://127.0.0.1:20817/android",
        headers = mapOf("X-Device-Id" to "fixture-device"), assignments = assignment)

    @Test fun clientSupportingHttpReceivesPhoneAsHttp() {
        val result = mergeGenericAcpServers(listOf(phone), runtime, supportsHttp = true,
            existingServers = JsonArray(emptyList()), supportsSse = true)
        assertEquals(JsonPrimitive("http"), result.single().jsonObject["type"])
    }

    @Test fun sseOnlyClientDoesNotReceivePhoneButKeepsOtherSseServers() {
        val ordinary = SharedMcpDefinition("ordinary", url = "https://example.invalid/sse", assignments = assignment)
        val result = mergeGenericAcpServers(listOf(phone, ordinary), runtime, supportsHttp = false,
            existingServers = JsonArray(emptyList()), supportsSse = true)
        assertEquals(JsonPrimitive("ordinary"), result.single().jsonObject["name"])
        assertEquals(JsonPrimitive("sse"), result.single().jsonObject["type"])
    }
}
