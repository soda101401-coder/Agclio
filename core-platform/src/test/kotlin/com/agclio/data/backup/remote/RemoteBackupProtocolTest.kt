package com.agclio.data.backup.remote

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.ZoneOffset
import java.util.Collections
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.kxml2.io.KXmlParser

class RemoteBackupProtocolTest {
    private class MockServer(val handle: (HttpExchange) -> Unit) : AutoCloseable {
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                try { handle(exchange) }
                catch (t: Throwable) {
                    errors.add(t)
                    runCatching { exchange.reply(500, "mock error") }
                } finally { exchange.close() }
            }
            start()
        }
        val origin = "http://127.0.0.1:${server.address.port}"
        fun client(rewriteGoogle: Boolean = false) = OkHttpClient.Builder()
            .followRedirects(false).retryOnConnectionFailure(false).apply {
                if (rewriteGoogle) addInterceptor { chain ->
                    val request = chain.request()
                    val local = request.url.newBuilder().scheme("http")
                        .host("127.0.0.1").port(server.address.port).build()
                    chain.proceed(request.newBuilder().url(local).build())
                }
            }.build()
        override fun close() {
            server.stop(0)
            assertTrue("Mock errors: $errors", errors.isEmpty())
        }
    }

    @Test fun driveDifferentIdsSameNameNeverFallBackOrOverwrite() {
        val deletes = mutableListOf<String>()
        var missingB = false
        var uploadStarted = false
        MockServer { x ->
            val path = x.requestURI.path
            when {
                path == "/token" -> x.reply(200, """{"access_token":"local-mock","expires_in":3600}""")
                path.contains("/upload/") -> { uploadStarted = true; x.reply(500, "unexpected upload") }
                path == "/drive/v3/files" -> {
                    val query = URLDecoder.decode(x.requestURI.rawQuery, Charsets.UTF_8)
                    if (query.contains("'root' in parents")) x.reply(200, """{"files":[{"id":"folder"}]}""")
                    else x.reply(200, """{"files":[{"id":"A","name":"same.zip","size":"1"},{"id":"B","name":"same.zip","size":"1"}]}""")
                }
                path == "/drive/v3/files/B" && x.requestMethod == "GET" ->
                    if (missingB) x.reply(404) else if (x.requestURI.rawQuery?.contains("alt=media") == true)
                        x.reply(200, "B")
                    else x.reply(200, """{"id":"B","name":"same.zip","parents":["folder"],"trashed":false,"mimeType":"application/zip"}""")
                path == "/drive/v3/files/B" && x.requestMethod == "DELETE" -> {
                    deletes += "B"; x.reply(204)
                }
                else -> error("Unexpected Drive operation ${x.requestMethod} $path")
            }
        }.use { server ->
            val storage = GoogleDriveBackupStorage(GoogleDriveBackupConfig("client", "secret", "token"), server.client(true))
            val files = storage.list().getOrThrow()
            assertEquals(listOf("A", "B"), files.map { it.remoteId })
            val selected = files.last()
            val out = File.createTempFile("drive-test", ".zip")
            try {
                assertTrue(storage.download(selected, out).isSuccess)
                assertEquals("B", out.readText())
                assertTrue(storage.delete(selected).isSuccess)
                missingB = true
                assertTrue(storage.delete(selected).isFailure)
                assertTrue(storage.download(selected, out).isFailure)
                assertTrue(storage.delete("same.zip").isFailure)
                assertTrue(storage.upload("same.zip", out).isFailure)
                assertEquals(listOf("B"), deletes)
                assertFalse(uploadStarted)
            } finally { out.delete() }
        }
    }

    @Test fun webDavUsesTheActualEncodedHrefAnd404IsFailure() {
        val deletes = mutableListOf<String>()
        MockServer { x ->
            when (x.requestMethod) {
                "PROPFIND" -> x.reply(207, """<D:multistatus xmlns:D="DAV:">
                    <D:response><D:href>/backup/literal+.zip</D:href></D:response>
                    <D:response><D:href>/backup/encoded%2B.zip</D:href></D:response>
                    <D:response><D:href>/backup/with%20space.zip</D:href></D:response>
                    <D:response><D:href>/other/outside.zip</D:href></D:response>
                    </D:multistatus>""")
                "DELETE" -> { deletes += x.requestURI.rawPath; x.reply(404) }
                else -> error("Unexpected WebDAV method ${x.requestMethod}")
            }
        }.use { server ->
            val storage = WebDavBackupStorage(WebDavBackupConfig(server.origin, "backup", "user", "pw"), server.client()) { KXmlParser() }
            val listed = storage.list().getOrThrow()
            assertEquals(listOf("literal+.zip", "encoded+.zip", "with space.zip"), listed.map { it.name })
            listed.forEach { assertTrue(storage.delete(it).isFailure) }
            assertEquals(listOf("/backup/literal+.zip", "/backup/encoded%2B.zip", "/backup/with%20space.zip"), deletes)
        }
    }

    @Test fun resumableUsesAcknowledgedRangeAndQueriesLostResponse() {
        val total = 512 * 1024
        val data = ByteArray(total) { (it % 251).toByte() }
        val source = File.createTempFile("drive-resume", ".bin").apply { writeBytes(data) }
        val ranges = mutableListOf<String>()
        try {
            MockServer { x ->
                val range = x.requestHeaders.getFirst("Content-Range")
                ranges += range
                val body = x.requestBody.readBytes()
                when (ranges.size) {
                    1 -> {
                        assertEquals("bytes 0-262143/$total", range)
                        assertArrayEquals(data.copyOfRange(0, 262144), body)
                        x.responseHeaders.add("Range", "bytes=0-131071"); x.reply(308)
                    }
                    2 -> {
                        assertEquals("bytes 131072-393215/$total", range)
                        assertArrayEquals(data.copyOfRange(131072, 393216), body)
                        // Native received the bytes but the transport lost the reply.
                        x.close()
                    }
                    3 -> {
                        assertEquals("bytes */$total", range)
                        assertTrue(body.isEmpty())
                        x.responseHeaders.add("Range", "bytes=0-393215"); x.reply(308)
                    }
                    4 -> {
                        assertEquals("bytes 393216-524287/$total", range)
                        assertArrayEquals(data.copyOfRange(393216, total), body)
                        x.reply(200, "{}")
                    }
                    else -> error("Unexpected resumable request")
                }
            }.use { server ->
                DriveResumableUpload(server.client(), 262144).upload(server.origin + "/session", source, total.toLong())
                assertEquals(4, ranges.size)
            }
        } finally { source.delete() }
    }

    @Test fun resumableMissingRangeAndPrematureEofCannotPretendSuccess() {
        val source = File.createTempFile("drive-no-range", ".bin").apply { writeBytes(ByteArray(20)) }
        var requests = 0
        try {
            MockServer { x ->
                requests++
                assertEquals("bytes 0-19/20", x.requestHeaders.getFirst("Content-Range"))
                // 308 without Range means zero acknowledged, so retry from offset zero.
                x.reply(308)
            }.use { server ->
                assertTrue(runCatching { DriveResumableUpload(server.client()).upload(server.origin, source, 20) }.isFailure)
                assertEquals(3, requests)
                assertTrue(runCatching { DriveResumableUpload(server.client()).upload(server.origin, source, 30) }.isFailure)
                assertEquals(3, requests)
            }
        } finally { source.delete() }
    }

    @Test fun resumableDoesNotAdvancePastShortenedSourceOrMissingFinalReceipt() {
        val size = 512 * 1024
        val source = File.createTempFile("drive-short", ".bin").apply { writeBytes(ByteArray(size)) }
        var requests = 0
        try {
            MockServer { x ->
                requests++
                x.requestBody.transferTo(java.io.OutputStream.nullOutputStream())
                java.io.RandomAccessFile(source, "rw").use { it.setLength(262144) }
                x.responseHeaders.add("Range", "bytes=0-262143")
                x.reply(308)
            }.use { server ->
                assertTrue(runCatching { DriveResumableUpload(server.client(), 262144)
                    .upload(server.origin, source, size.toLong()) }.isFailure)
                assertEquals(1, requests)
            }
            source.writeBytes(ByteArray(20))
            requests = 0
            MockServer { x ->
                requests++
                x.requestBody.transferTo(java.io.OutputStream.nullOutputStream())
                if (requests == 1) assertEquals("bytes 0-19/20", x.requestHeaders.getFirst("Content-Range"))
                else assertEquals("bytes */20", x.requestHeaders.getFirst("Content-Range"))
                // All bytes were acknowledged, but 308 never confirms completion.
                x.responseHeaders.add("Range", "bytes=0-19"); x.reply(308)
            }.use { server ->
                assertTrue(runCatching { DriveResumableUpload(server.client())
                    .upload(server.origin, source, 20) }.isFailure)
                assertEquals(4, requests)
            }
        } finally { source.delete() }
    }

    @Test fun s3SignsExactOpaqueTokenAndFailsInsteadOfReturningPartialPage() {
        val token = "1 +/="
        var failSecond = false
        var sawSecond = 0
        MockServer { x ->
            val query = x.requestURI.rawQuery
            if (query.contains("continuation-token")) {
                sawSecond++
                val expected = "continuation-token=1%20%2B%2F%3D&list-type=2&prefix=p%2F"
                assertEquals(expected, query)
                val amzDate = x.requestHeaders.getFirst("x-amz-date")
                val at = Instant.from(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).parse(amzDate))
                val url = okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1")
                    .port(x.localAddress.port).addPathSegment("bucket").encodedQuery(expected).build()
                val expectedAuth = S3SigV4.signHeaders("GET", url, expected,
                    S3SigV4.sha256Hex(ByteArray(0)), "access", "secret", "us-east-1", now = at)["Authorization"]
                assertEquals(expectedAuth, x.requestHeaders.getFirst("Authorization"))
                if (failSecond) x.reply(500) else x.reply(200,
                    """<ListBucketResult><IsTruncated>false</IsTruncated><Contents><Key>p/second.zip</Key><Size>2</Size></Contents></ListBucketResult>""")
            } else x.reply(200,
                """<ListBucketResult><IsTruncated>true</IsTruncated><NextContinuationToken>$token</NextContinuationToken><Contents><Key>p/first.zip</Key><Size>1</Size></Contents></ListBucketResult>""")
        }.use { server ->
            val storage = S3BackupStorage(S3BackupConfig(server.origin, "bucket", "us-east-1", "p", "access", "secret"), server.client()) { KXmlParser() }
            assertEquals(listOf("p/first.zip", "p/second.zip"), storage.list().getOrThrow().map { it.remoteId })
            failSecond = true
            assertTrue(storage.list().isFailure)
            assertEquals(2, sawSecond)
        }
    }

    companion object {
        private fun HttpExchange.reply(code: Int, text: String = "") {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty()) sendResponseHeaders(code, -1)
            else { sendResponseHeaders(code, bytes.size.toLong()); responseBody.use { it.write(bytes) } }
        }
    }
}
