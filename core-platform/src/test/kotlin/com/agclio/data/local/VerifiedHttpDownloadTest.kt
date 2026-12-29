package com.agclio.data.local

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class VerifiedHttpDownloadTest {
    private fun fixture(run: (String, java.io.File, MutableList<Pair<String?, String?>>) -> Unit,
                        respond: (HttpExchange, Int) -> Unit) {
        val requests = mutableListOf<Pair<String?, String?>>()
        val errors = mutableListOf<Throwable>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                requests += exchange.requestHeaders.getFirst("Range") to exchange.requestHeaders.getFirst("If-Range")
                respond(exchange, requests.size)
            } catch (failure: Throwable) {
                errors += failure
                runCatching { exchange.sendResponseHeaders(500, -1) }
            } finally { exchange.close() }
        }
        server.start()
        val dir = Files.createTempDirectory("verified-http").toFile()
        val file = java.io.File(dir, "target").apply { writeText("prior") }
        try {
            run("http://127.0.0.1:${server.address.port}/asset", file, requests)
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf("target"), dir.listFiles().orEmpty().map { it.name })
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    private fun fetch(url: String, file: java.io.File, progress: ((Long, Long) -> Unit)? = null) =
        VerifiedHttpDownload.downloadRoute(client, url, file, "fixture", progress)

    @Test fun completesMultiple206OnlyAfterLastByte() = fixture({ url, file, requests ->
        val ticks = mutableListOf<Pair<Long,Long>>()
        fetch(url,file){ received,total -> ticks += received to total }
        assertEquals("abcdef", file.readText())
        assertEquals(listOf(null to null, "bytes=3-" to "\"v1\""), requests)
        assertEquals(6L to 6L, ticks.last())
        assertEquals(3L to 6L, ticks.first())
    }, { x,n -> x.reply(206, if(n==1) "abc" else "def", if(n==1) "bytes 0-2/6" else "bytes 3-5/6", "\"v1\"") })

    @Test fun ignoredRangeReplacesRatherThanCombinesAnd416RestartsSameRoute() = fixture({ url,file,requests ->
        fetch(url,file)
        assertEquals("new-body",file.readText())
        assertEquals(listOf(null to null, "bytes=3-" to "\"v1\"", null to null),requests)
    }, { x,n ->
        when(n) {
            1 -> x.reply(206,"abc","bytes 0-2/6","\"v1\"")
            2 -> x.reply(416,"")
            else -> x.reply(200,"new-body")
        }
    })

    @Test fun ifRangeChangedToFull200DoesNotAppend() = fixture({ url,file,requests ->
        fetch(url,file)
        assertEquals("replacement",file.readText())
        assertEquals(2,requests.size)
    }, { x,n -> if(n==1) x.reply(206,"abc","bytes 0-2/6","\"v1\"") else x.reply(200,"replacement") })

    @Test fun failsMismatchedRangeChangedValidatorShortBodyAndUnknownTotal() {
        for ((range,body,etag) in listOf(
            Triple("bytes 2-4/6","def","\"v1\""),
            Triple("bytes 3-5/6","def","\"v2\""),
            Triple("bytes 3-5/6","d","\"v1\""),
            Triple("bytes 3-5/*","def","\"v1\""),
        )) fixture({ url,file,requests ->
            assertTrue(runCatching { fetch(url,file) }.isFailure)
            assertEquals("prior",file.readText())
            assertEquals(2,requests.size)
        }, { x,n -> if(n==1) x.reply(206,"abc","bytes 0-2/6","\"v1\"") else x.reply(206,body,range,etag) })
    }

    @Test fun incompleteUnidentified206NeverPublishesAnd409DoesNotCrossAppend() = fixture({ url,file,requests ->
        assertTrue(runCatching { fetch(url,file) }.isFailure)
        assertEquals("prior",file.readText())
        assertTrue(runCatching { fetch(url,file) }.isFailure)
        assertEquals("prior",file.readText())
        fetch(url,file)
        assertEquals("fresh",file.readText())
        assertEquals(listOf(null to null, null to null, null to null),requests)
    }, { x,n -> when(n) { 1 -> x.reply(206,"abc","bytes 0-2/6"); 2 -> x.reply(409,""); else -> x.reply(200,"fresh") } })

    @Test fun ordinaryEmptyFileIsValidButActualShortHttpBodyIsNot() = fixture({ url,file,requests ->
        fetch(url,file)
        assertEquals(0L,file.length())
        file.writeText("prior")
        assertTrue(runCatching { fetch(url,file) }.isFailure)
        assertEquals("prior",file.readText())
        assertEquals(2,requests.size)
    }, { x,n ->
        if (n==1) x.reply(200,"")
        else {
            x.responseHeaders.add("Content-Range","bytes 0-2/3")
            x.sendResponseHeaders(206,3)
            x.responseBody.write(byteArrayOf(65))
            // Closing an underfilled fixed-length server reply may itself throw.
            runCatching { x.responseBody.close() }
        }
    })

    companion object {
        private fun HttpExchange.reply(code:Int,text:String,range:String?=null,etag:String?=null) {
            range?.let { responseHeaders.add("Content-Range",it) }
            etag?.let { responseHeaders.add("ETag",it) }
            val bytes=text.toByteArray()
            sendResponseHeaders(code, if(bytes.isEmpty()) -1 else bytes.size.toLong())
            if(bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
        }
    }
}
