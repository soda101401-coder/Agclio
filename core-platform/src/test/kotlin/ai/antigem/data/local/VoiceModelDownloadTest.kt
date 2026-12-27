package ai.antigem.data.local

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VoiceModelDownloadTest {
    private val data = "verified model fixture".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    @Test fun fallbackAndVerifiedPublication() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/bad") { it.sendResponseHeaders(503, -1); it.close() }
        server.createContext("/good") { it.sendResponseHeaders(200, data.size.toLong()); it.responseBody.use { out -> out.write(data) } }
        server.start()
        try {
            val target = File(dir, "model")
            var retries = 0
            val base = "http://127.0.0.1:${server.address.port}"
            VoiceModelDownload.download(OkHttpClient(), listOf("$base/bad", "$base/good"), target, sha,
                data.size.toLong(), data.size.toLong(), { _, _ -> }, { retries++ })
            assertEquals(1, retries)
            assertArrayEquals(data, target.readBytes())
            assertFalse(File(dir, "model.part").exists())
            val bad = runCatching { VoiceModelDownload.download(OkHttpClient(), listOf("$base/good"), target,
                "0".repeat(64), data.size.toLong(), data.size.toLong(), { _, _ -> }, {}) }
            assertTrue(bad.isFailure)
            assertArrayEquals(data, target.readBytes())
        } finally { server.stop(0); dir.deleteRecursively() }
        Unit
    }

    @Test fun cancelBlockedTransferRemovesPartialFile() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val opened = CountDownLatch(1)
        val finish = CountDownLatch(1)
        server.createContext("/slow") { e ->
            try {
                e.sendResponseHeaders(200, 1024L)
                e.responseBody.write(byteArrayOf(1))
                e.responseBody.flush()
                opened.countDown()
                finish.await(20, TimeUnit.SECONDS)
            } finally { e.close() }
        }
        server.start()
        try {
            val target = File(dir, "model")
            val job = launch(Dispatchers.IO) {
                VoiceModelDownload.download(OkHttpClient(), listOf("http://127.0.0.1:${server.address.port}/slow"),
                    target, null, 1024, 1024, { _, _ -> }, {})
            }
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            withTimeout(3000) { job.cancelAndJoin() }
            assertFalse(target.exists())
            assertFalse(File(dir, "model.part").exists())
        } finally { finish.countDown(); server.stop(0); dir.deleteRecursively() }
        Unit
    }
}
