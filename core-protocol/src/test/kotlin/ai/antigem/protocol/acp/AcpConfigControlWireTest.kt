package ai.antigem.protocol.acp

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpConfigControlWireTest {
    private class Transport : AcpConnection.Transport {
        override val isOpen = true
        private val responses = Channel<String>(Channel.UNLIMITED)
        val writes = mutableListOf<JsonObject>()

        override fun send(message: String) {
            val request = Json.parseToJsonElement(message).jsonObject
            val id = request.getValue("id").jsonPrimitive.content
            val result = if (request["method"] == JsonPrimitive("initialize")) """{"protocolVersion":1}""" else {
                writes.add(request)
                """{"configOptions":[{"id":"research-depth-2030","currentValue":"audit","type":"select","options":[{"value":"audit","name":"Audit"}]}]}"""
            }
            check(responses.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""").isSuccess)
        }

        override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String? {
            for (response in responses) onMessage(response)
            return null
        }

        override fun close(force: Boolean) { responses.close() }
    }

    @Test
    fun novelAdvertisedIdUsesItsExactNativeIdAndFullResponse() = runBlocking {
        val t = Transport()
        AcpConnection(t, onNotification = {}, onPermission = { error("Unexpected permission request") }, onDiagnostic = {}).use { c ->
            val client = AcpClient.initialize(c)
            var result: JsonObject? = null
            val reply = client.setConfigOption("native-a", "research-depth-2030", JsonPrimitive("audit"),
                beforeWrite = { assertTrue(t.writes.isEmpty()) }, onResponse = { result = it })
            val write = t.writes.single()
            val params = write.getValue("params").jsonObject
            assertEquals(JsonPrimitive("session/set_config_option"), write["method"])
            assertEquals(JsonPrimitive("native-a"), params["sessionId"])
            assertEquals(JsonPrimitive("research-depth-2030"), params["configId"])
            assertEquals(JsonPrimitive("audit"), params["value"])
            assertEquals(reply, result)
        }
    }

    @Test
    fun staleBindingGatePreventsBothModernAndLegacyModelWrites() = runBlocking {
        val t = Transport()
        AcpConnection(t, onNotification = {}, onPermission = { error("Unexpected permission request") }, onDiagnostic = {}).use { c ->
            val client = AcpClient.initialize(c)
            val error = IllegalStateException("owner changed")
            fun assertStaleOwner(failure: Throwable?) {
                // Coroutine stack recovery can copy the exception but retains its original cause.
                assertTrue(generateSequence(failure) { it.cause }.any { it === error })
            }
            assertStaleOwner(runCatching { client.setConfigOption("native-a", "reasoning", JsonPrimitive("x"),
                beforeWrite = { throw error }) }.exceptionOrNull())
            assertStaleOwner(runCatching { client.setModel("native-a", "x",
                beforeWrite = { throw error }) }.exceptionOrNull())
            assertTrue(t.writes.isEmpty())
        }
    }
}
