package ai.antigem.data.agent.opencode

import ai.antigem.data.local.ExternalPtyEvent
import ai.antigem.data.local.ExternalPtyTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The official socket sends replay first, then one binary NUL/JSON cursor.
 * OpenCode counts UTF-16 units (JS string.length), not UTF-8 bytes.
 * One attachment per renderer; an explicit re-open gets a fresh ticket/replay. */
internal class OpenCodePtyAttachment(
    private val inspect: suspend () -> OpenCodePtyInfo,
    private val connect: suspend (WebSocketListener) -> WebSocket,
    private val resizeNative: suspend (Int, Int) -> Unit,
) : ExternalPtyTransport {
    private sealed interface Frame {
        data class Text(val text: String) : Frame
        data class Cursor(val offset: Long) : Frame
    }

    private val started = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val socket = AtomicReference<WebSocket?>()

    override suspend fun attach(consume: suspend (ExternalPtyEvent) -> Unit) {
        check(started.compareAndSet(false, true))
        val initial = inspect()
        if (!initial.running) {
            consume(ExternalPtyEvent.Exited(initial.exitCode))
            return
        }
        val frames = Channel<Frame>(128)
        val disconnected = AtomicBoolean(false)
        val listener = object : WebSocketListener() {
            private fun offer(ws: WebSocket, frame: Frame) {
                if (frames.trySend(frame).isFailure) {
                    frames.close(IOException("Native PTY output buffer unavailable"))
                    ws.cancel()
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 128 * 1024) {
                    frames.close(IOException("Native PTY frame too large")); webSocket.cancel()
                } else offer(webSocket, Frame.Text(text))
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size > 0 && bytes[0] == 0.toByte()) {
                    val cursor = OpenCodeNativePtyTransport.cursor(bytes)
                    if (cursor == null) {
                        frames.close(IOException("Invalid PTY cursor")); webSocket.cancel()
                    } else offer(webSocket, Frame.Cursor(cursor))
                } else {
                    if (bytes.size > 256 * 1024) {
                        frames.close(IOException("Native PTY frame too large")); webSocket.cancel()
                    } else onMessage(webSocket, bytes.utf8())
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                disconnected.set(true)
                ready.set(false)
                // Never echo 1005/1006/1015 which OkHttp rejects with IllegalArgumentException.
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                disconnected.set(true)
                ready.set(false)
                frames.close()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                disconnected.set(true)
                ready.set(false)
                frames.close(IOException("Native PTY socket disconnected"))
            }
        }
        try {
            val ws = connect(listener)
            socket.set(ws)
            var replayUnits = 0L
            // The cursor must arrive before accepting user input. Bound initial
            // replay wait but do not time out an otherwise idle interactive shell.
            val replayReady = withTimeoutOrNull(15_000) {
                while (true) {
                    when (val frame = frames.receive()) {
                        is Frame.Text -> {
                            replayUnits += frame.text.length
                            consume(ExternalPtyEvent.Output(frame.text.toByteArray(Charsets.UTF_8)))
                        }
                        is Frame.Cursor -> {
                            val truncated = replayTruncated(frame.offset, replayUnits)
                            ready.set(true)
                            if (disconnected.get()) ready.set(false)
                            consume(ExternalPtyEvent.Ready(truncated))
                            break
                        }
                    }
                }
                true
            }
            if (replayReady != true) throw IOException("Native PTY replay deadline expired")
            for (frame in frames) {
                check(frame is Frame.Text) { "Unexpected second PTY replay boundary" }
                consume(ExternalPtyEvent.Output(frame.text.toByteArray(Charsets.UTF_8)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A socket loss alone is not a process exit. Check authoritative state below.
        } finally {
            ready.set(false)
            socket.getAndSet(null)?.cancel()
            frames.cancel()
        }
        val current = inspect()
        if (!current.running) consume(ExternalPtyEvent.Exited(current.exitCode))
        else throw IOException("Native PTY detached; reconnect explicitly")
    }

    companion object {
        internal fun replayTruncated(cursor: Long, deliveredUtf16Units: Long): Boolean {
            require(deliveredUtf16Units >= 0 && cursor >= deliveredUtf16Units)
            return cursor > deliveredUtf16Units
        }
    }

    override suspend fun write(bytes: ByteArray) {
        require(bytes.size in 1..8192)
        check(ready.get()) { "Native PTY is not attached" }
        val ws = checkNotNull(socket.get())
        // Server decodes UTF-8. Reject malformed split input instead of silently dropping it.
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes))
        check(ws.queueSize() <= 64 * 1024 && ws.send(bytes.toByteString())) { "Native PTY input not queued" }
    }

    override suspend fun resize(rows: Int, cols: Int) {
        require(rows in 1..65535 && cols in 1..65535)
        check(ready.get())
        resizeNative(rows, cols)
    }
}
