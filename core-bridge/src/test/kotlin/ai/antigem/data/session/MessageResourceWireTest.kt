package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class MessageResourceWireTest {
    @Test fun exactOwnerAndMessageAreSentAndStaleIntentNeverReads() = runBlocking {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            val request = chain.request()
            assertEquals("/api/v2/resources/content", request.url.encodedPath)
            assertEquals("work", request.url.queryParameter("profile"))
            assertEquals("claude", request.url.queryParameter("provider"))
            assertEquals("same", request.url.queryParameter("conversationId"))
            assertEquals("message", request.url.queryParameter("messageId"))
            assertEquals("a".repeat(64), request.url.queryParameter("resourceId"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("image".toResponseBody("application/octet-stream".toMediaType())).build()
        }.build()
        val api = AgclioSessionClient({ "http://127.0.0.1:1" }, httpClient = client)
        val key = SessionKey("work", ProviderId.CLAUDE, "same")
        val rejected = ByteArrayOutputStream()
        assertTrue(runCatching { api.copyResource(key,"message","a".repeat(64),emptyMap(),rejected) { false } }.isFailure)
        assertEquals(0, requests)
        assertEquals(0, rejected.size())
        val body = ByteArrayOutputStream()
        api.copyResource(key,"message","a".repeat(64),emptyMap(),body) { true }
        assertEquals("image", body.toString("UTF-8"))
        assertEquals(1, requests)
    }
}
