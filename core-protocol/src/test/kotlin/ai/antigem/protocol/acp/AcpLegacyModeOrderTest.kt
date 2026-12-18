package ai.antigem.protocol.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpLegacyModeOrderTest {
    @Test
    fun responseBoundaryDoesNotOverwriteTheFollowingNativeMode() = runBlocking {
        val frames = Channel<String>(Channel.UNLIMITED)
        val events = mutableListOf<String>()
        val nativeUpdate = CompletableDeferred<Unit>()
        val transport = object : AcpConnection.Transport {
            override val isOpen = true
            override fun send(message: String) {
                val request = Json.parseToJsonElement(message).jsonObject
                val id = request.getValue("id").jsonPrimitive.content
                if (request["method"] == JsonPrimitive("initialize")) {
                    check(frames.trySend("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""").isSuccess)
                } else {
                    assertEquals(JsonPrimitive("session/set_mode"), request["method"])
                    assertEquals(JsonPrimitive("plan"), request["params"]?.jsonObject?.get("modeId"))
                    check(frames.trySend("""{"jsonrpc":"2.0","id":$id,"result":{}}""").isSuccess)
                    check(frames.trySend("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"c","update":{"sessionUpdate":"current_mode_update","currentModeId":"code"}}}""").isSuccess)
                }
            }
            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String? {
                for (frame in frames) onMessage(frame)
                return null
            }
            override fun close(force: Boolean) { frames.close() }
        }
        AcpConnection(transport, onNotification = { message ->
            val event = message.getValue("params").jsonObject.getValue("update").jsonObject
            events.add("native:" + event.getValue("currentModeId").jsonPrimitive.content)
            nativeUpdate.complete(Unit)
        }, onPermission = { error("Unexpected approval") }, onDiagnostic = {}).use { connection ->
            val client = AcpClient.initialize(connection)
            // A caller continuation can be postponed while the reader handles the following native frame.
            client.setMode("c", "plan", onResponse = { events.add("ack:plan") })
            withTimeout(5000) { nativeUpdate.await() }
            assertEquals(listOf("ack:plan", "native:code"), events)
        }
    }
}
