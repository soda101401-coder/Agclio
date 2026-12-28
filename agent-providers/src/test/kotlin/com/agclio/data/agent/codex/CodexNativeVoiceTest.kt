package com.agclio.data.agent.codex

import com.agclio.core.voice.CodexRealtimeEvent
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

class CodexNativeVoiceTest {
    @Test
    fun chatGptVoiceNegotiatesOnlyOnItsOriginalThreadAndStops() = runBlocking {
        withTimeout(5_000) {
            LocalRelay(this, peerAudio = true).use { relay ->
                relay.bridge.setMuted(true)
                relay.bridge.start(relay.observed::add).getOrThrow()
                assertEquals("v=fixture-answer", relay.media.answer)
                assertTrue(relay.media.enabled)
                assertTrue(relay.media.muted)
                assertEquals(listOf(CodexRealtimeEvent.Started), relay.observed.toList())
                val start = relay.requests.single()
                val params = start.getValue("params").jsonObject
                assertEquals("native-thread", params.getValue("threadId").jsonPrimitive.content)
                assertEquals("v3", params.getValue("version").jsonPrimitive.content)
                assertEquals("webrtc", params.getValue("transport").jsonObject.getValue("type").jsonPrimitive.content)
                assertEquals("v=fixture-offer", params.getValue("transport").jsonObject.getValue("sdp").jsonPrimitive.content)
                relay.bridge.appendAudio(byteArrayOf(1, 2, 3, 4))
                assertEquals(1, relay.requests.size) // Media never uploads as RPC PCM.
                relay.media.onEvent("{\"type\":\"response.created\"}")
                relay.media.onEvent("{\"type\":\"output_audio_buffer.started\"}")
                assertEquals(CodexRealtimeEvent.PeerSpeaking, relay.observed.last())
                relay.bridge.interruptOutput()
                assertEquals(listOf("{\"type\":\"response.cancel\"}", "{\"type\":\"output_audio_buffer.clear\"}"), relay.media.sent)
                relay.bridge.setMuted(false)
                assertFalse(relay.media.muted)
                relay.bridge.stop()
                assertTrue(relay.media.closed)
                assertEquals("thread/realtime/stop", relay.requests.last().getValue("method").jsonPrimitive.content)
                assertEquals("native-thread", relay.requests.last().getValue("params").jsonObject.getValue("threadId").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun offerPreparationDoesNotWaitForTheEventSocket() = runBlocking {
        withTimeout(5_000) {
            LocalRelay(this, peerAudio = true, openSocketOnOffer = true).use { relay ->
                relay.bridge.start(relay.observed::add).getOrThrow()
                assertTrue(relay.media.enabled)
                assertEquals(1, relay.requests.size)
                relay.bridge.stop()
            }
        }
    }

    @Test
    fun rejectedNegotiationNeverOpensTheMicrophone() = runBlocking {
        withTimeout(5_000) {
            LocalRelay(this, peerAudio = true, nativeError = true).use { relay ->
                assertTrue(relay.bridge.start(relay.observed::add).isFailure)
                assertFalse(relay.media.enabled)
                assertFalse(relay.observed.contains(CodexRealtimeEvent.Started))
                relay.bridge.stop()
                assertTrue(relay.media.closed)
            }
        }
    }

    @Test
    fun leavingOriginalOwnerBeforeOfferCompletesDoesNotStartOrStopAnotherCall() = runBlocking {
        withTimeout(5_000) {
            LocalRelay(this, peerAudio = true, mayStart = { false }).use { relay ->
                assertTrue(relay.bridge.start(relay.observed::add).isFailure)
                assertFalse(relay.media.enabled)
                assertTrue(relay.requests.isEmpty())
                relay.bridge.stop()
                assertTrue(relay.media.closed)
                assertTrue(relay.requests.isEmpty())
            }
        }
    }

    @Test
    fun keyAccountKeepsRawPcmAndDoesNotOpenPeer() = runBlocking {
        withTimeout(5_000) {
            assertTrue(codexUsesPeerAudio(Json.parseToJsonElement("{\"account\":{\"type\":\"chatgpt\"}}").jsonObject))
            assertFalse(codexUsesPeerAudio(Json.parseToJsonElement("{\"account\":{\"type\":\"apiKey\"}}").jsonObject))
            LocalRelay(this, peerAudio = false).use { relay ->
                relay.bridge.start(relay.observed::add).getOrThrow()
                relay.bridge.appendAudio(byteArrayOf(1, 2))
                assertEquals("websocket", relay.requests.first().getValue("params").jsonObject
                    .getValue("transport").jsonObject.getValue("type").jsonPrimitive.content)
                assertEquals("thread/realtime/appendAudio", relay.requests.last().getValue("method").jsonPrimitive.content)
                assertFalse(relay.media.enabled)
                relay.bridge.stop()
            }
        }
    }

    private class TestMedia : CodexRealtimeBridge.Media {
        lateinit var onEvent: (String) -> Unit
        var answer: String? = null
        var enabled = false
        var muted = false
        var closed = false
        val sent = mutableListOf<String>()
        var onOffer: () -> Unit = {}
        override suspend fun offer(): String { onOffer(); return "v=fixture-offer" }
        override suspend fun accept(answer: String) { this.answer = answer }
        override fun enable() { enabled = true }
        override fun mute(value: Boolean) { muted = value }
        override fun send(message: String) = sent.add(message)
        override fun close() { closed = true }
    }

    private class LocalRelay(
        scope: CoroutineScope, peerAudio: Boolean, nativeError: Boolean = false,
        openSocketOnOffer: Boolean = false,
        mayStart: () -> Boolean = { true },
    ) : AutoCloseable {
        val observed = CopyOnWriteArrayList<CodexRealtimeEvent>()
        val requests = CopyOnWriteArrayList<JsonObject>()
        val media = TestMedia()
        private val events = Channel<CodexSocketEvent>(Channel.UNLIMITED)
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/codex/rpc") { exchange ->
                val req = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
                requests.add(req)
                if (req.getValue("method").jsonPrimitive.content == "thread/realtime/start") {
                    emit("thread/realtime/sdp", "unrelated", "sdp", "v=wrong-conversation")
                    if (nativeError) emit("thread/realtime/error", "native-thread", "message", "Voice unavailable")
                    else {
                        emit("thread/realtime/sdp", "native-thread", "sdp", "v=fixture-answer")
                        emit("thread/realtime/started", "native-thread", "version", "v3")
                    }
                }
                val reply = "{}".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            start()
        }

        val bridge = CodexRealtimeBridge(
            "native-thread", scope, peerAudio,
            rpc = { method, params, timeout ->
                val url = URI.create("http://127.0.0.1:${server.address.port}/api/codex/rpc").toURL()
                val conn = url.openConnection()
                conn.connectTimeout = timeout.toInt()
                conn.readTimeout = timeout.toInt()
                conn.doOutput = true
                conn.getOutputStream().bufferedWriter().use { io ->
                    io.write(buildJsonObject {
                        put("method", method)
                        put("params", params)
                    }.toString())
                }
                conn.getInputStream().use { it.readBytes() }
            },
            events = { events.receiveAsFlow() },
            mediaFactory = { listener, _ -> media.apply { onEvent = listener } },
            mayStart = mayStart,
        )

        init {
            if (openSocketOnOffer) media.onOffer = { events.trySend(CodexSocketEvent.Opened) }
            else events.trySend(CodexSocketEvent.Opened)
        }
        private fun emit(method: String, owner: String, field: String, value: String) {
            events.trySend(CodexSocketEvent.Frame(buildJsonObject {
                put("type", "bridge_line")
                put("data", buildJsonObject {
                    put("method", method)
                    put("params", buildJsonObject { put("threadId", owner); put(field, value) })
                })
            }))
        }

        override fun close() {
            events.close()
            server.stop(0)
        }
    }
}
