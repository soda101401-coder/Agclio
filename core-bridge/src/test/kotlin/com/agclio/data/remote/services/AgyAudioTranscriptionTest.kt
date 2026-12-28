package com.agclio.data.remote.services

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AgyAudioTranscriptionTest {
    @Test fun nativeReadyPcmPartialAndFinalThroughRealGrpcWeb() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val ready = CompletableDeferred<Unit>()
            val partial = CompletableDeferred<Unit>()
            val texts = mutableListOf<String>()
            val result = fixture.rpc().run("cascade-one", flow {
                assertTrue(ready.isCompleted)
                emit(ByteArray(3_200) { 7 })
                withTimeout(3_000) { partial.await() }
                emit(ByteArray(3_840) { 8 })
            }, onReady = { ready.complete(Unit) }, onPartial = {
                texts.add(it)
                if (it == "partial") partial.complete(Unit)
            })
            assertEquals("final transcript", result)
            assertEquals(listOf("partial", "final transcript"), texts)
            assertEquals("cascade-one", fixture.start.getString("cascadeId"))
            assertEquals("audio/pcm;rate=16000", fixture.start.getString("mimeType"))
            assertEquals(listOf(0, 1, 2), fixture.chunks.map { it.getInt("sequenceNumber") })
            assertEquals(listOf(3_200, 3_200, 640), fixture.chunks.map { Base64.getDecoder().decode(it.getString("data")).size })
            assertTrue(fixture.chunks.all { it.getString("sessionId") == "native-audio" })
            assertEquals(2, fixture.ends.single().getInt("lastSequenceNumber"))
        }
    }

    @Test fun independentSpeechServiceReturnsFinalTextWithoutAnyChatCascade() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val ready = CompletableDeferred<Unit>()
            val result = fixture.rpc().run(null, flow {
                assertTrue(ready.isCompleted)
                emit(ByteArray(3_200) { 5 })
            }, onReady = { ready.complete(Unit) }, onPartial = {})
            assertEquals("final transcript", result)
            assertFalse(fixture.start.has("cascadeId"))
            assertEquals("native-audio", fixture.chunks.single().getString("sessionId"))
            assertEquals("native-audio", fixture.ends.single().getString("sessionId"))
        }
    }

    @Test fun cancellationEndsOnlyOriginalSessionAndCancelsStreamWithoutReplay() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val partial = CompletableDeferred<Unit>()
            val job = launch {
                fixture.rpc().run(null, flow {
                    emit(ByteArray(3_200) { 4 })
                    awaitCancellation()
                }, {}, { partial.complete(Unit) })
                fail("Cancelled transcription returned success")
            }
            withTimeout(3_000) { partial.await() }
            withTimeout(5_000) { job.cancelAndJoin() }
            assertEquals(1, fixture.chunks.size)
            assertEquals("native-audio", fixture.ends.single().getString("sessionId"))
            assertEquals(0, fixture.ends.single().getInt("lastSequenceNumber"))
            assertFalse(fixture.start.has("cascadeId")) // no synthetic native Cascade for an empty draft
        }
    }

    @Test fun uploadErrorIsNotRetriedAndPartialNeverBecomesFinal() = runBlocking<Unit> {
        Fixture(failUpload = true).use { fixture ->
            val failure = runCatching {
                fixture.rpc().run("cascade-one", flow {
                    emit(ByteArray(3_200))
                    emit(ByteArray(3_200))
                }, {}, {})
            }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(1, fixture.chunks.size)
        }
    }

    @Test fun bindingChangeStopsBeforeSendingNewFrames() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val failure = runCatching {
                fixture.rpc().run("cascade-one", flow {
                    fixture.bound.set(false)
                    emit(ByteArray(3_200))
                }, {}, {})
            }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(fixture.chunks.isEmpty())
            assertTrue(fixture.ends.isEmpty())
        }
    }

    private class Fixture(private val failUpload: Boolean = false) : AutoCloseable {
        val bound = AtomicBoolean(true)
        lateinit var start: JSONObject
        val chunks = CopyOnWriteArrayList<JSONObject>()
        val ends = CopyOnWriteArrayList<JSONObject>()
        private val first = CountDownLatch(1)
        private val end = CountDownLatch(1)
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        private val base get() = "http://127.0.0.1:${server.address.port}"
        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                try {
                    val req = body(exchange)
                    when (exchange.requestURI.path.substringAfterLast('/')) {
                        "StreamAudioTranscription" -> {
                            start = req
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.write(data("""{"ready":{"sessionId":"native-audio"}}"""))
                            exchange.responseBody.flush()
                            if (first.await(5, TimeUnit.SECONDS)) {
                                exchange.responseBody.write(data("""{"transcription":{"text":"partial"}}"""))
                                exchange.responseBody.flush()
                            }
                            if (end.await(5, TimeUnit.SECONDS)) {
                                exchange.responseBody.write(data("""{"transcription":{"text":"final transcript","isFinal":true}}"""))
                                exchange.responseBody.write(data("""{"complete":{}}"""))
                                exchange.responseBody.write(trailer(0))
                            }
                        }
                        "SendAudioChunk" -> {
                            chunks.add(req)
                            first.countDown()
                            reply(exchange, trailer(if (failUpload) 7 else 0))
                        }
                        "EndAudioSession" -> {
                            ends.add(req)
                            reply(exchange, trailer(0))
                            end.countDown()
                        }
                        else -> exchange.sendResponseHeaders(404, -1)
                    }
                } catch (_: java.io.IOException) {
                    // Cancellation deliberately closes a real streaming HTTP exchange.
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        fun rpc() = AgyAudioTranscription(
            stream = { body ->
                channelFlow {
                    val call = client.newCall(AgyGrpcWebJson.buildRequest(base, "StreamAudioTranscription", body))
                    AgyGrpcWebJson.stream(call, "StreamAudioTranscription", { check(bound.get()) }) { send(it) }
                }.flowOn(Dispatchers.IO)
            },
            unary = { method, req ->
                withContext(Dispatchers.IO) {
                    check(bound.get())
                    AgyGrpcWebJson.unary(client, base, method, req)
                    check(bound.get())
                }
            }
        )
        private fun body(exchange: HttpExchange): JSONObject {
            val bytes = exchange.requestBody.use { it.readBytes() }
            assertEquals(0, bytes.first().toInt())
            return JSONObject(String(bytes, 5, bytes.size - 5, Charsets.UTF_8))
        }
        private fun reply(exchange: HttpExchange, bytes: ByteArray) {
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }
        private fun data(value: String) = AgyGrpcWebJson.encodeFrame(value.toByteArray())
        private fun trailer(status: Int): ByteArray =
            data("grpc-status: $status\r\n").also { it[0] = 0x80.toByte() }
        override fun close() {
            first.countDown()
            end.countDown()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            server.stop(0)
            executor.shutdownNow()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
