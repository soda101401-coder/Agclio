package ai.antigem.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
