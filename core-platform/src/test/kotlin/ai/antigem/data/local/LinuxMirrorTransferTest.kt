package ai.antigem.data.local

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LinuxMirrorTransferTest {
    @Test fun defaultFastTimeoutsAllowNormalDomesticMirrorLatency() {
        val policy = LinuxMirrorTransfer(OkHttpClient(), fast = true)
        assertEquals(LinuxMirrorTransfer.DEFAULT_FAST_CONNECT_TIMEOUT_MS.toInt(), policy.client.connectTimeoutMillis)
        assertEquals(LinuxMirrorTransfer.DEFAULT_FAST_READ_TIMEOUT_MS.toInt(), policy.client.readTimeoutMillis)
        assertEquals(LinuxMirrorTransfer.DEFAULT_FAST_WRITE_TIMEOUT_MS.toInt(), policy.client.writeTimeoutMillis)
    }

    @Test fun stalledTransferMovesToNextMirrorWithoutWaitingForServer() {
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = pool
        server.createContext("/stall") { exchange ->
            with(exchange) {
                sendResponseHeaders(200, 0)
                responseBody.write(65)
                responseBody.flush()
                release.await(5, TimeUnit.SECONDS)
                close()
            }
        }
        server.createContext("/healthy") { exchange ->
            with(exchange) {
                sendResponseHeaders(200, 1)
                responseBody.write(66)
                close()
            }
        }
        server.start()
        try {
            val policy = LinuxMirrorTransfer(
                OkHttpClient(),
                fast = true,
                connectTimeoutMs = 1_000L,
                readTimeoutMs = 1_000L,
                writeTimeoutMs = 1_000L,
            )
            fun call(path: String) = policy.client.newCall(Request.Builder()
                .url("http://127.0.0.1:${server.address.port}/$path").build())
            val start = System.nanoTime()
            val failure = assertThrows(SocketTimeoutException::class.java) {
                call("stall").execute().use { response ->
                    val stream = checkNotNull(response.body).byteStream()
                    assertEquals(65, stream.read())
                    stream.read()
                }
            }
            policy.recordFailure(failure)
            assertTrue(policy.takeTimeout())
            call("healthy").execute().use { assertEquals("B", checkNotNull(it.body).string()) }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2500)
        } finally {
            release.countDown()
            server.stop(0)
            pool.shutdownNow()
        }
    }
}
