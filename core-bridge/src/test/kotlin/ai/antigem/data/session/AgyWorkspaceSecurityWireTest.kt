package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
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

class AgyWorkspaceSecurityWireTest {
    @Test fun sendsOnlyScopedWorkspaceIntentAndReadsNativeReceipt() = runBlocking {
        val wire = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/api/v2/agy/workspaces/security", request.url.encodedPath)
            if (request.method == "GET") {
                assertEquals("app:termux", request.url.queryParameter("runtimeId"))
                assertEquals("12", request.url.queryParameter("generation"))
            } else {
                assertEquals("POST", request.method)
                val raw = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val intent = SessionRuntimeJson.parseToJsonElement(raw).jsonObject
                assertEquals("patch", intent["action"]!!.jsonPrimitive.content)
                assertEquals("workspace-p", intent["projectId"]!!.jsonPrimitive.content)
                assertEquals("ARTIFACT_REVIEW_MODE_ALWAYS", intent["artifactReviewMode"]!!.jsonPrimitive.content)
                assertFalse(intent.containsKey("permissionGrants"))
                assertFalse(intent.containsKey("fileAccessPolicy"))
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"runtimeId":"app:termux","generation":12,"applied":false,"projects":[{"id":"workspace-p","name":"P","isInheritingGlobal":false,"localExecution":true,"artifactReviewMode":"ARTIFACT_REVIEW_MODE_AUTO"}]}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = AgclioV2ServicesClient({ "http://127.0.0.1:1" }, httpClient = wire)
        assertEquals(12L, client.agyWorkspaceSecurity("app:termux", 12).getOrThrow().generation)
        val result = client.updateAgyWorkspaceSecurity(AgyWorkspaceSecurityIntent("patch", 12, "app:termux", "workspace-p",
            artifactReviewMode = "ARTIFACT_REVIEW_MODE_ALWAYS")).getOrThrow()
        assertFalse(result.applied)
        assertEquals("ARTIFACT_REVIEW_MODE_AUTO", result.projects.single().artifactReviewMode)
    }
}
