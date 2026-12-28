package com.agclio.core.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real loopback HTTP and WebSocket transport; fixture is not an authenticated AGY Hub. */
class AgyNativeVoiceSocketTest {
    @Test fun healthPreviewAndBidirectionalNativeAudioUseOneCascade() = runBlocking<Unit> {
        val server = ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val worker = Executors.newSingleThreadExecutor()
        val fixture = worker.submit {
            repeat(2) { index ->
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val req = readRequest(BufferedInputStream(socket.getInputStream()))
                    val path = if (index == 0) "/voice/health" else "/voices/fola_1.mp3"
                    assertEquals("GET $path HTTP/1.1", req.first)
                    assertEquals("test-owner", req.second["x-test-hub"])
                    val payload = if (index == 0) ByteArray(0) else byteArrayOf(73, 68, 51)
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(payload)
                    out.flush()
                }
            }
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val input = BufferedInputStream(socket.getInputStream())
                val (request, headers) = readRequest(input)
                assertTrue(request.startsWith("GET /voice/ws?"))
                assertTrue(request.contains("conversation_id=cascade-test"))
                assertTrue(request.contains("sample_rate=16000"))
                assertTrue(request.contains("voice=Fola"))
                assertEquals("test-owner", headers["x-test-hub"])
                assertEquals(AgyVoiceClient.SUBPROTOCOL, headers["sec-websocket-protocol"])
                val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                    (headers.getValue("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()
                ))
                val out = socket.getOutputStream()
                out.write(("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: ${AgyVoiceClient.SUBPROTOCOL}\r\n\r\n").toByteArray())
                // Native transport can receive the first microphone packet after HTTP 101,
                // while the call UI is still CONNECTING; LISTENING is a separate status.
                out.flush()
                assertEquals(0x82, input.read())
                val length = input.read()
                assertTrue(length and 0x80 != 0)
                val mask = input.readNBytes(4)
                val data = input.readNBytes(length and 0x7f)
                assertArrayEquals(byteArrayOf(0x12, 4, 1, 2, 3, 4),
                    data.mapIndexed { i, b -> (b.toInt() xor mask[i % 4].toInt()).toByte() }.toByteArray())
                val status = byteArrayOf(0x12, 0x10, 0x08, 0x02, 0x32, 0x0c) + "cascade-test".toByteArray()
                out.write(frame(status))
                out.write(frame(byteArrayOf(0x0a, 4, 9, 8, 7, 6, 0x4a, 0)))
                out.flush()
            }
        }
        val client = AgyVoiceClient()
        try {
            val target = AgyVoiceTarget("http://127.0.0.1:${server.localPort}", "cascade-test", 42,
                headers = mapOf("X-Test-Hub" to "test-owner"))
            assertEquals(AgyVoiceHealth.Ready, client.checkHealth(target, maxAttempts = 1))
            assertArrayEquals(byteArrayOf(73, 68, 51), client.fetchVoicePreview(target, "Fola"))
            val events = LinkedBlockingQueue<AgyVoiceEvent>()
            val sent = java.util.concurrent.CompletableFuture<Boolean>()
            client.connect(target, onOpen = { sent.complete(client.sendAudioPcm(byteArrayOf(1, 2, 3, 4))) },
                onEvent = { events.offer(it) })
            assertTrue(sent.get(5, TimeUnit.SECONDS))
            val ready = events.poll(5, TimeUnit.SECONDS) as? AgyVoiceEvent.Status
            assertNotNull(ready)
            assertEquals(AgyVoiceState.LISTENING, ready!!.state)
            assertEquals("cascade-test", ready.cascadeId)
            val audio = events.poll(5, TimeUnit.SECONDS) as? AgyVoiceEvent.OutputAudioChunk
            assertNotNull(audio)
            assertArrayEquals(byteArrayOf(9, 8, 7, 6), audio!!.pcm24k)
            assertEquals(AgyVoiceEvent.ClearAudio, events.poll(5, TimeUnit.SECONDS))
            fixture.get(5, TimeUnit.SECONDS)
        } finally {
            client.disconnect()
            server.close()
            worker.shutdownNow()
        }
    }

    private fun frame(payload: ByteArray): ByteArray = byteArrayOf(0x82.toByte(), payload.size.toByte()) + payload

    private fun readRequest(input: InputStream): Pair<String, Map<String, String>> {
        fun line(): String {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                check(next != -1)
                if (next == 10) return bytes.toString(Charsets.US_ASCII.name()).trimEnd('\r')
                bytes.write(next)
                check(bytes.size() < 16_384)
            }
        }
        val first = line()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val value = line()
            if (value.isEmpty()) break
            headers[value.substringBefore(':').lowercase()] = value.substringAfter(':').trim()
        }
        return first to headers
    }
}
