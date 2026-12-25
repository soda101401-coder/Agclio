package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AcpCompactWireTest {
    @Test fun advertisedCommandUsesRawScopedSendAndHonorsOwnerFence() = runBlocking {
        var writes = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            writes++
            val request = chain.request()
            assertEquals("/api/v2/sessions/command", request.url.encodedPath)
            assertEquals("work", request.url.queryParameter("profile"))
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val json = SessionRuntimeJson.parseToJsonElement(body).jsonObject
            assertEquals("send", json["command"]!!.jsonPrimitive.content)
            assertEquals("acp", json["provider"]!!.jsonPrimitive.content)
            assertEquals("native", json["conversationId"]!!.jsonPrimitive.content)
            assertEquals("/compact", json["input"]!!.jsonPrimitive.content)
            assertEquals("my-txn", json["clientTxnId"]!!.jsonPrimitive.content)
            assertFalse(json.containsKey("attachments"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"result":{"written":true}}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = AgclioSessionClient({ "http://127.0.0.1:1" }, httpClient = http)
        val key = SessionKey("work", ProviderId.ACP, "native")
        val moved = client.sendTurn(key, JsonPrimitive("/compact"), clientTxnId = "my-txn", mayDispatch = { false })
        assertEquals("notDispatched", (moved.exceptionOrNull() as SessionCommandFailure).outcome)
        assertEquals(0, writes)
        val sent = client.sendTurn(key, JsonPrimitive("/compact"), clientTxnId = "my-txn")
        assertEquals(JsonPrimitive(true), sent.getOrThrow().jsonObject["written"])
        assertEquals(1, writes)
    }
}
