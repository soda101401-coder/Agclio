package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexCloudFavoritesWireTest {
    private fun fixture(body: String, status: Int = 200, observed: MutableList<String>): AgclioV2ServicesClient {
        val wire = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/api/v2/codex/cloud/workspaces", request.url.encodedPath)
            assertEquals("profile-a", request.header(AgclioV2ServicesClient.PROFILE_HEADER))
            observed += request.method
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(body.toResponseBody()).build()
        }.build()
        return AgclioV2ServicesClient({ "http://localhost" }, httpClient = wire)
    }

    @Test fun authoritativeEmptyIsValidAndProfileIsExplicit() = runBlocking {
        val calls = mutableListOf<String>()
        val client = fixture("""{"success":true,"profile":"profile-a","workspaces":[]}""", observed = calls)
        assertTrue(client.codexCloudWorkspaces("profile-a").getOrThrow().isEmpty())
        assertEquals(listOf("GET"), calls)
    }

    @Test fun wrongOrMissingProfileAndNativeRefusalNeverProduceAWriteReceipt() = runBlocking {
        val request = CodexCloudWorkspaceMutationV2Request(action = "upsert", id = "env", label = "Environment")
        for ((body, status) in listOf(
            """{"success":true,"profile":"profile-b","workspaces":[]}""" to 200,
            """{"success":true,"workspaces":[]}""" to 200,
            """{"success":false,"error":"persistence denied"}""" to 403,
        )) {
            val calls = mutableListOf<String>()
            assertTrue(fixture(body, status, calls).mutateCodexCloudWorkspaces(request, "profile-a").isFailure)
            assertEquals(listOf("POST"), calls)
        }
    }

    @Test fun confirmedMutationReturnsRustCatalog() = runBlocking {
        val calls = mutableListOf<String>()
        val client = fixture("""{"success":true,"profile":"profile-a","workspaces":[{"id":"env","label":"Environment"}]}""", observed = calls)
        val receipt = client.mutateCodexCloudWorkspaces(
            CodexCloudWorkspaceMutationV2Request(action = "upsert", id = "env", label = "Environment"), "profile-a",
        ).getOrThrow()
        assertEquals("Environment",receipt.workspaces.single().label)
        assertEquals(listOf("POST"),calls)
    }
}
