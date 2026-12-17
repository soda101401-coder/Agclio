package ai.antigem.data.local

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class LinuxImageRouteTest {
    @Test fun slowWorkingSourceSurvivesAndDeadMirrorDoesNotBlockNextSource() = runBlocking {
        val releaseDead = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newCachedThreadPool()
        server.executor = pool
        val slowStarted = System.nanoTime()
        val requests = ConcurrentHashMap<Job, Call>()
        server.createContext("/dead") { exchange ->
            releaseDead.await(18, TimeUnit.SECONDS)
            exchange.close()
        }
        server.createContext("/slow-checksum") { exchange ->
            Thread.sleep(12_200)
            val bytes = "checksum verified".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/unusable") { exchange ->
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        server.start()
        val http = OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).build()
        fun route(path: String, check: (Int) -> Unit) = LinuxImageRoute(path) {
            val job = checkNotNull(currentCoroutineContext()[Job])
            val call = http.newCall(Request.Builder().url("http://127.0.0.1:${server.address.port}$path").build())
            requests[job] = call
            try { call.execute().use { response -> check(response.code); checkNotNull(response.body).string() } }
            finally { requests.remove(job) }
        }
        try {
            val winner = withTimeout(17_000) {
                raceLinuxImageRoutes(
                    listOf(route("/dead") {}, route("/slow-checksum") { assertEquals(200, it) },
                        route("/unusable") {
                            assertEquals(503, it)
                            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - slowStarted) < 6_000)
                            throw IOException("HTTP 503")
                        }),
                    cancelCalls = { requests[it]?.cancel() }, staggerMs = 200,
                ) { it }
            }
            assertEquals("checksum verified", winner)
            assertTrue(requests.isEmpty())
        } finally {
            releaseDead.countDown()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test fun fallbackGetsAProbeWhileAllPreferredSlotsAreStalled() = runBlocking {
        val started = List(3) { CompletableDeferred<Unit>() }
        val stalls = started.mapIndexed { index, signal ->
            LinuxImageRoute<String>("Stalled mirror $index") {
                signal.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val fallback = LinuxImageRoute("Official fallback") {
            started.forEach { it.await() }
            "verified image"
        }
        val winner = raceLinuxImageRoutes(
            stalls, cancelCalls = {}, staggerMs = 0, discoveryBudgetMs = 1_000,
            fallback = fallback,
        ) { it }
        assertEquals("verified image", winner)
    }

    @Test fun sourceFailuresKeepTheirPhaseAndUnfinishedSourcesHaveABudget() = runBlocking {
        val error = runCatching {
            raceLinuxImageRoutes(
                listOf(LinuxImageRoute<Int>("Checksum provider") {
                    imageStage("checksum") { throw IOException("HTTP 403") }
                }, LinuxImageRoute("Blob provider") { 2 }, LinuxImageRoute("Stalled provider") {
                    kotlinx.coroutines.delay(10_000)
                    3
                }),
                cancelCalls = {},
                staggerMs = 0, discoveryBudgetMs = 500,
            ) { imageStage("download") { throw IOException("SHA-256 mismatch") } }
        }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("Checksum provider: checksum: HTTP 403"))
        assertTrue(error.message!!.contains("Blob provider: download: SHA-256 mismatch"))
        assertTrue(error.message!!.contains("Stalled provider: testing timed out"))
    }

    @Test fun parentCancellationReachesActiveProbe() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val job = launch {
            raceLinuxImageRoutes(listOf(LinuxImageRoute("source") {
                started.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() }
                finally { stopped.complete(Unit) }
            }), cancelCalls = {}) { Unit }
        }
        withTimeout(3_000) {
            started.await()
            job.cancelAndJoin()
            stopped.await()
        }
    }

    @Test fun archiveSniffRejectsHtmlAndRejectsFalseRange() {
        val source = LinuxImageSources.domestic(LinuxTerminalRuntime.UBUNTU).first()
        assertFalse(LinuxImageSources.archiveHeader(source, "<html>mirror login</html>".toByteArray()))
        assertTrue(LinuxImageSources.archiveHeader(source, byteArrayOf(0x1f, 0x8b.toByte(), 8)))
        assertEquals(1000L, linuxProbeRangeSize("bytes 0-31/1000"))
        assertNull(linuxProbeRangeSize("bytes 0-1/1000"))
    }
}
