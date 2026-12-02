package ai.antigem.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RustLocalBridgeTest {
    @Test
    fun packagedBridgeServesPrivatePortAndStopsWhenSessionCloses() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
        val session = RustLocalBridge.start(context)
        session.use {
            val health = Request.Builder().url("${it.baseUrl}/api/health").build()
            client.newCall(health).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", JSONObject(checkNotNull(response.body).string()).getString("status"))
            }
            val status = Request.Builder().url("${it.baseUrl}/api/status")
            client.newCall(status.build()).execute().use { response ->
                assertEquals(401, response.code)
            }
            client.newCall(status.header(it.authHeaderName, "1").build()).execute().use { response ->
                assertEquals(200, response.code)
            }
        }
        assertFalse(session.isAlive)
    }
    @Test
    fun restartedBridgeRejectsPreviousInstanceCredential() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
        val old = RustLocalBridge.start(context)
        old.close()
        RustLocalBridge.start(context).use { current ->
            assertNotEquals(old.generation, current.generation)
            assertNotEquals(old.authHeaderName, current.authHeaderName)
            val status = Request.Builder().url("${current.baseUrl}/api/status")
            client.newCall(status.header(old.authHeaderName, "1").build()).execute().use {
                assertEquals(401, it.code)
            }
        }
    }

    @Test
    fun localAgyCliStatusIsServedByTheAppComponentManager() {
        assumeFalse(ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint())
        val url = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val client = ai.antigem.data.remote.AgyBridgeService.instance.client
        val request = Request.Builder().url("$url/api/agy/cli").build()
        client.newCall(request).execute().use {
            assertEquals(200, it.code)
            val body = JSONObject(checkNotNull(it.body).string())
            assertEquals("app", body.getString("managed_by"))
            body.getBoolean("installed")
            body.getBoolean("deployed")
        }
    }

}
