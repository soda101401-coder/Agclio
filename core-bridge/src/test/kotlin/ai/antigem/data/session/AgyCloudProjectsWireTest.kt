package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyCloudProjectsWireTest {
    private fun fixture(ownerProfile: String, ownerRuntime: String = "runtime-a", ownerGeneration: Long = 7): AgclioV2ServicesClient {
        val body = """{"success":true,"runtimeId":"$ownerRuntime","projects":[],"owner":{"host":"host-a","runtimeId":"$ownerRuntime","generation":$ownerGeneration,"profile":"$ownerProfile","account":"account-a"}}"""
        val wire = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/api/v2/agy/cloud/projects", request.url.encodedPath)
            assertEquals("profile-a", request.header(AgclioV2ServicesClient.PROFILE_HEADER))
            assertEquals("runtime-a", request.url.queryParameter("runtimeId"))
            assertEquals("7", request.url.queryParameter("generation"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(body.toResponseBody()).build()
        }.build()
        return AgclioV2ServicesClient({ "http://localhost" }, httpClient = wire)
    }

    @Test fun cloudInventoryBindsTheRequestedNativeAccountScope() = runBlocking {
        val result = fixture("profile-a").agyCloudProjects("runtime-a", 7, profile = "profile-a").getOrThrow()
        assertTrue(result.projects.isEmpty())
        assertEquals("account-a", result.owner?.account)
    }

    @Test fun refusesDifferentProfileRuntimeOrGeneration() = runBlocking {
        assertTrue(fixture("profile-b").agyCloudProjects("runtime-a", 7, profile = "profile-a").isFailure)
        assertTrue(fixture("profile-a", "runtime-b").agyCloudProjects("runtime-a", 7, profile = "profile-a").isFailure)
        assertTrue(fixture("profile-a", ownerGeneration = 8).agyCloudProjects("runtime-a", 7, profile = "profile-a").isFailure)
    }
}
