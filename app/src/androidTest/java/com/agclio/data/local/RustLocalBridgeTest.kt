package com.agclio.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RustLocalBridgeTest {
    private suspend fun owner(context: android.content.Context): RuntimeSharedBridgeConnection {
        val before = RuntimeHostClient.sharedBridgeOwner(context)
        assumeTrue("Use a development installation without outstanding native tasks",
            before.phase == RuntimeSharedBridgePhase.IDLE || before.phase == RuntimeSharedBridgePhase.FAILED)
        val request = RuntimeHostClient.startSharedBridgeOwner(context, before.serviceGeneration)
        return kotlinx.coroutines.withTimeout(35_000) {
            var snapshot = RuntimeHostClient.sharedBridgeOwner(context)
            while (snapshot.ownerRequest != request || snapshot.phase == RuntimeSharedBridgePhase.STARTING) {
                kotlinx.coroutines.delay(100)
                snapshot = RuntimeHostClient.sharedBridgeOwner(context)
            }
            check(snapshot.phase == RuntimeSharedBridgePhase.RUNNING && snapshot.baseUrl != null) {
                snapshot.error ?: "Private Android Bridge did not become ready"
            }
            snapshot
        }
    }

    private suspend fun stop(context: android.content.Context, owner: RuntimeSharedBridgeConnection) {
        RuntimeHostClient.stopSharedBridgeOwner(context, owner)
        val stopped = kotlinx.coroutines.withTimeout(25_000) {
            var snapshot = RuntimeHostClient.sharedBridgeOwner(context)
            while (snapshot.phase == RuntimeSharedBridgePhase.STOPPING) {
                kotlinx.coroutines.delay(100)
                snapshot = RuntimeHostClient.sharedBridgeOwner(context)
            }
            snapshot
        }
        assertEquals(RuntimeSharedBridgePhase.IDLE, stopped.phase)
    }

    @Test
    fun packagedBridgeServesPrivatePortAndStopsWithItsServiceOwner() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("agclioBridgeOwnerAcceptance") == "true")
        val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
        val session = owner(context)
        try {
            val health = Request.Builder().url("${session.baseUrl}/api/health").build()
            client.newCall(health).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", JSONObject(checkNotNull(response.body).string()).getString("status"))
            }
            val status = Request.Builder().url("${session.baseUrl}/api/status")
            client.newCall(status.build()).execute().use { response -> assertEquals(401, response.code) }
            client.newCall(status.header(checkNotNull(session.authHeaderName), "1").build()).execute().use { response ->
                assertEquals(200, response.code)
            }
        } finally {
            RuntimeHostClient.stopForAppExit(context)
            val retired = RuntimeHostClient.sharedBridgeOwner(context)
            assertEquals(session.serviceGeneration, retired.serviceGeneration)
            assertEquals(session.ownerRequest, retired.ownerRequest)
            assertEquals(RuntimeSharedBridgePhase.IDLE, retired.phase)
            RuntimeHostClient.disconnect()
        }
    }

    @Test
    fun coldRuntimeAcpAuthReachesNativeRegistryBeforeLaunchingCli() = kotlinx.coroutines.runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("agclioBridgeOwnerAcceptance") == "true")
        val context = instrumentation.targetContext
        val runtime = RuntimeEnvironments.current(context)
        assumeTrue(runtime.isInstalled && runtime.supportsStdio &&
            !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint())
        val profile = AgentPersistentStorage.activeProfile(context)
        val session = owner(context)
        try {
            // Traverse the real Rust -> :runtime Android prepare -> Rust ACP registry
            // callback with a deliberately absent provider. No credentials, install,
            // login attempt, or changes to the registered provider catalog.
            val providerId = "startup-fixture-${java.util.UUID.randomUUID()}"
            val payload = JSONObject().put("provider", "acp").put("action", "methods")
                .put("params", JSONObject().put("providerId", providerId).put("cwd", runtime.homePath))
            val request = Request.Builder()
                .url("${session.baseUrl}/api/v2/auth/action?profile=$profile&runtimeId=${runtime.id}")
                .header(checkNotNull(session.authHeaderName), "1")
                .header("X-Agclio-Persistence-Environment", "shared:$profile")
                .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
            client.newCall(request).execute().use { response ->
                val body = checkNotNull(response.body).string()
                assertTrue("A deliberately unregistered provider must fail", !response.isSuccessful)
                assertTrue("Expected real registry result, received $body", body.contains("ACP provider is not registered"))
            }
        } finally {
            stop(context, session)
            RuntimeHostClient.disconnect()
        }
    }

    @Test
    fun restartedBridgeRejectsPreviousInstanceCredential() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("agclioBridgeOwnerAcceptance") == "true")
        val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
        val old = owner(context)
        stop(context, old)
        val current = owner(context)
        try {
            assertNotEquals(old.bridgeGeneration, current.bridgeGeneration)
            assertNotEquals(old.authHeaderName, current.authHeaderName)
            val status = Request.Builder().url("${current.baseUrl}/api/status")
            client.newCall(status.header(checkNotNull(old.authHeaderName), "1").build()).execute().use {
                assertEquals(401, it.code)
            }
        } finally {
            stop(context, current)
            RuntimeHostClient.disconnect()
        }
    }

    @Test
    fun localAgyCliStatusIsServedByTheAppComponentManager() {
        assumeFalse(com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        LocalCliJobs.initialize(context)
        val status = LocalCliJobs.agyStatus()
        assertEquals(status.path.isNotEmpty(), status.installed)
    }

}
