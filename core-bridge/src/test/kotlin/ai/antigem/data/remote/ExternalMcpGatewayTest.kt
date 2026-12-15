package ai.antigem.data.remote

import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ExternalMcpGatewayTest {
    private val gateway = ExternalMcpGateway
    private val calls = AtomicInteger()
    private lateinit var url: String
    private lateinit var key: String

    @Before fun start() {
        assertNull(gateway.state.value.url)
        gateway.start { calls.incrementAndGet(); true }
        val deadline = System.nanoTime() + 4_000_000_000L
        while (gateway.state.value.starting && System.nanoTime() < deadline) Thread.sleep(10)
        url = checkNotNull(gateway.state.value.url)
        assertEquals("127.0.0.1", URI(url).host)
        key = checkNotNull(gateway.authorizationForCopy())
    }

    @After fun stop() = gateway.stop()

    private fun request(body: String, auth: String? = key, status: Int = 200, extra: Pair<String, String>? = null,
                        suffix: String = "", method: String = "POST"): String {
        val conn = URI(url + suffix).toURL().openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 2000
            conn.readTimeout = 3000
            conn.requestMethod = method
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            if (auth != null) conn.setRequestProperty("Authorization", auth)
            if (extra != null) conn.setRequestProperty(extra.first, extra.second)
            if (method == "POST") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            assertEquals(status, conn.responseCode)
            if (status >= 400) "" else conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    private val list = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
    private val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"agclio_check_exact_alarm","arguments":{}}}"""

    @Test fun handshakeAndNotification() {
        for (version in listOf("2025-03-26", "2025-06-18", "2025-11-25")) {
            val init = """{"jsonrpc":"2.0","id":"a","method":"initialize","params":{"protocolVersion":"$version","clientInfo":{"name":"mock","version":"1"},"capabilities":{}}}"""
            assertTrue(request(init).contains(version))
        }
        assertTrue(gateway.state.value.connected)
        assertEquals("", request("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", status = 202))
        assertTrue(request(list).contains("agclio_status"))
        assertTrue(request(call.replace("agclio_check_exact_alarm", "agclio_status")).contains("ready"))
        request("", method = "GET", status = 405)
    }

    @Test fun authorizationAndTransport() {
        request(list, auth = null, status = 401)
        request(list, auth = "Bearer invalid", status = 401)
        request(list, auth = null, extra = "X-API-Key" to "ignored", status = 401)
        request(list, suffix = "?token=ignored", status = 400)
        request(list, extra = "MCP-Protocol-Version" to "unknown", status = 400)
        request(" ".repeat(16385), status = 413)
        request("not-json", status = 400)
        assertFalse(gateway.state.value.connected)
    }

    @Test fun individualOptIns() {
        for (check in ExternalMcpGateway.Check.entries) {
            val req = call.replace("agclio_check_exact_alarm", check.tool)
            assertTrue(request(req).contains("error"))
            gateway.allowCheck(check, true)
            assertTrue(request(list).contains(check.tool))
            assertTrue(request(req).contains(check.label + "=true"))
            gateway.allowCheck(check, false)
            assertFalse(request(list).contains(check.tool))
            assertTrue(request(req).contains("error"))
        }
        assertEquals(3, calls.get())
    }

    @Test fun idlePairExpiresWithoutFurtherRequests() {
        gateway.stop()
        gateway.startFor(500) { true }
        val deadline = System.nanoTime() + 4_000_000_000L
        while (gateway.state.value.starting && System.nanoTime() < deadline) Thread.sleep(10)
        assertNotNull(gateway.authorizationForCopy())
        while (gateway.state.value.url != null && System.nanoTime() < deadline) Thread.sleep(10)
        assertNull(gateway.authorizationForCopy())
        assertEquals(ExternalMcpGateway.State(), gateway.state.value)
    }

    @Test fun limitedToolsAndRotation() {
        assertFalse(request(list).contains("agclio_check_exact_alarm"))
        assertTrue(request(call).contains("error"))
        gateway.allowCheck(ExternalMcpGateway.Check.ALARM, true)
        assertTrue(request(call.replace("{}", """{"extra":"unsupported"}""")).contains("error"))
        for (other in listOf("agclio_run_shell","agclio_dispatch_task","agclio_trigger_automation","agclio_get_recent_runs")) {
            assertTrue(request(call.replace("agclio_check_exact_alarm", other)).contains("error"))
        }
        assertEquals(0, calls.get())
        assertTrue(request(call).contains("canScheduleExactAlarms=true"))
        assertEquals(1, calls.get())
        gateway.rotate()
        request(call, status = 401)
        assertTrue(request(call, gateway.authorizationForCopy()).contains("error"))
        assertEquals(1, calls.get())
        gateway.stop()
        assertNull(gateway.authorizationForCopy())
        assertNull(gateway.state.value.url)
    }
}
