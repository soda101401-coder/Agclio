package ai.antigem.data.local

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import java.security.MessageDigest

class LinuxImageRangeTest {
    @Test fun verifiedCacheAndCompletePartialAvoidNetwork() = runBlocking {
        val directory = Files.createTempDirectory("agclio-image-cache").toFile()
        try {
            val bytes = "verified layer".toByteArray()
            val expected = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val file = File(directory, "layer.blob")
            file.writeBytes(bytes)
            var progress = 0
            // Invalid URL makes any accidental network request fail immediately.
            LinuxEnvironmentManager.downloadVerified("not-a-url", null, expected, bytes.size.toLong(), file, OkHttpClient()) { progress = it }
            assertEquals(100, progress)
            assertArrayEquals(bytes, file.readBytes())
            val partial = File(directory, file.name + ".partial")
            assertTrue(file.renameTo(partial))
            LinuxEnvironmentManager.downloadVerified("not-a-url", null, expected, bytes.size.toLong(), file, OkHttpClient()) {}
            assertArrayEquals(bytes, file.readBytes())
            assertFalse(partial.exists())
        } finally { directory.deleteRecursively() }
    }

    @Test fun stalledDownloadKeepsPartialForAnotherMirror() = runBlocking {
        val directory = Files.createTempDirectory("agclio-image-mirrors").toFile()
        val release = CountDownLatch(1)
        val range = java.util.concurrent.atomic.AtomicReference<String?>()
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bytes = "abcdef".toByteArray()
        server.executor = pool
        server.createContext("/slow") { exchange ->
            try {
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes, 0, 3)
                exchange.responseBody.flush()
                release.await(5, TimeUnit.SECONDS)
            } finally { exchange.close() }
        }
        server.createContext("/next") { exchange ->
            try {
                range.set(exchange.requestHeaders.getFirst("Range"))
                exchange.responseHeaders.set("Content-Range", "bytes 3-5/6")
                exchange.sendResponseHeaders(206, 3)
                exchange.responseBody.write(bytes, 3, 3)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val client = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build()
            val base = "http://127.0.0.1:${server.address.port}"
            val file = File(directory, "layer.blob")
            val digest = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val failure = runCatching {
                LinuxEnvironmentManager.downloadVerified("$base/slow", null, digest, 6, file, client) {}
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(3L, File(directory, file.name + ".partial").length())
            LinuxEnvironmentManager.downloadVerified("$base/next", null, digest, 6, file, client) {}
            assertEquals("bytes=3-", range.get())
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            release.countDown()
            server.stop(0)
            pool.shutdownNow()
            directory.deleteRecursively()
        }
    }

    @Test fun badDigestIsNotPublishedAndNextSourceCanSucceed() = runBlocking {
        val directory = Files.createTempDirectory("agclio-image-digest").toFile()
        val file = File(directory, "layer.blob")
        val good = "good".toByteArray()
        val digest = "sha256:" + MessageDigest.getInstance("SHA-256").digest(good)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        for ((path, data) in listOf("/bad" to "evil".toByteArray(), "/good" to good)) {
            server.createContext(path) { exchange ->
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.use { it.write(data) }
            }
        }
        server.start()
        val client = OkHttpClient()
        val base = "http://127.0.0.1:${server.address.port}"
        try {
            val failure = runCatching {
                LinuxEnvironmentManager.downloadVerified("$base/bad", null, digest, 4, file, client) {}
            }.exceptionOrNull()
            assertEquals("Image layer SHA-256 mismatch", failure?.message)
            assertFalse(file.exists())
            assertFalse(File(directory, "layer.blob.partial").exists())
            LinuxEnvironmentManager.downloadVerified("$base/good", null, digest, 4, file, client) {}
            assertArrayEquals(good, file.readBytes())
        } finally {
            server.stop(0)
            directory.deleteRecursively()
        }
    }

    @Test fun onlyExactRemainingRangeAccepted() {
        assertTrue(LinuxEnvironmentManager.validRange("bytes 5-9/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 0-9/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 5-8/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 5-9/11", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange(null, 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 0-9/10", 0, 10))
    }
}
