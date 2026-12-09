package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshHostEvent
import ai.antigem.protocol.dsh.DshMuxFrame
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshRemoteException
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * WebSocket multiplexer over `/api/remote.mux` for official DeepSeek Harness (`dsh web`).
 *
 * Manages:
 * - Single shared WebSocket with automatic `$events` ready handshake per generation.
 * - Logical streams (`account/watch`, `session/follow`, etc.) multiplexed by `streamId`.
 * - Broadcast [hostEvents] (`emit`, `waterfall` approvals/questions, `cancel`).
 * - Exponential backoff reconnect on link loss.
 */
class DshMuxClient(
    private val connection: DshConnection,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    enum class ConnectionState { IDLE, CONNECTING, CONNECTED, UNAUTHORIZED, CLOSED }

    data class Generation(
        val number: Int,
        val clientId: String,
        val hostHome: String
    )

    class StreamHandle internal constructor(
        val streamId: String,
        internal val channel: Channel<JsonElement>,
        private val onCancel: () -> Unit
    ) {
        fun asFlow(): Flow<JsonElement> = flow {
            try {
                for (item in channel) {
                    emit(item)
                }
            } finally {
                cancel()
            }
        }

        fun cancel() {
            channel.close()
            onCancel()
        }
    }

    private val _state = MutableStateFlow(ConnectionState.IDLE)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _generation = MutableStateFlow<Generation?>(null)
    val generation: StateFlow<Generation?> = _generation.asStateFlow()

    private val _hostEvents = MutableSharedFlow<DshHostEvent>(extraBufferCapacity = 128)
    val hostEvents: SharedFlow<DshHostEvent> = _hostEvents.asSharedFlow()

    private val _pendingWaterfalls = MutableStateFlow<Map<String, DshHostEvent.Waterfall>>(emptyMap())
    val pendingWaterfalls: StateFlow<Map<String, DshHostEvent.Waterfall>> = _pendingWaterfalls.asStateFlow()

    private val activeSocket = AtomicReference<WebSocket?>(null)
    private val streams = ConcurrentHashMap<String, Channel<JsonElement>>()
    private val generationSeq = AtomicInteger(0)
    private val retryAttempt = AtomicInteger(0)

    @Volatile
    private var eventsStreamId: String? = null

    @Volatile
    private var readyDeferred = CompletableDeferred<Generation>()

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var closed = false

    /** Starts connecting if idle and suspends until a `$events` ready generation is established. */
    suspend fun awaitReady(timeoutMs: Long = 15_000L): Generation {
        if (closed) throw IOException("DshMuxClient is closed")
        _generation.value?.let { return it }
        ensureConnecting()
        val deferred = readyDeferred
        return withTimeout(timeoutMs) { deferred.await() }
    }

    /** Opens a logical mux stream on the active ready generation. */
    suspend fun openStream(endpoint: String, args: JsonObject = buildJsonObject {}): StreamHandle {
        awaitReady()
        val socket = activeSocket.get() ?: throw IOException("DSH mux WebSocket not connected")
        val streamId = UUID.randomUUID().toString()
        val channel = Channel<JsonElement>(capacity = Channel.UNLIMITED)
        streams[streamId] = channel

        val frame = DshProtocol.encodeMuxOpen(streamId, endpoint, args)
        if (!socket.send(frame)) {
            streams.remove(streamId)
            channel.close(IOException("Failed to send mux open frame for $endpoint"))
            throw IOException("Failed to send mux open frame for $endpoint")
        }

        return StreamHandle(streamId, channel) {
            if (streams.remove(streamId) != null) {
                runCatching { activeSocket.get()?.send(DshProtocol.encodeMuxCancel(streamId)) }
            }
        }
    }

    /** Marks a waterfall approval/question as locally resolved after `$events/result` succeeds. */
    fun markWaterfallResolved(eventId: String) {
        val current = _pendingWaterfalls.value
        if (eventId in current) {
            _pendingWaterfalls.value = current - eventId
            _hostEvents.tryEmit(DshHostEvent.Cancel(eventId))
        }
    }

    /** Drops current socket and reconnects immediately (e.g., after re-login). */
    fun reconnectNow() {
        if (closed) return
        retryAttempt.set(0)
        reconnectJob?.cancel()
        val old = activeSocket.getAndSet(null)
        old?.close(4000, "reconnect")
        _generation.value = null
        readyDeferred = CompletableDeferred()
        ensureConnecting()
    }

    fun close() {
        if (closed) return
        closed = true
        reconnectJob?.cancel()
        _state.value = ConnectionState.CLOSED
        _generation.value = null
        val err = IOException("DshMuxClient closed")
        if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(err)
        failAllStreams(err)
        activeSocket.getAndSet(null)?.close(1000, "closed")
    }

    @Synchronized
    private fun ensureConnecting() {
        if (closed) return
        if (activeSocket.get() != null) return
        if (_state.value == ConnectionState.CONNECTING) return

        _state.value = ConnectionState.CONNECTING
        val eventsId = UUID.randomUUID().toString()
        eventsStreamId = eventsId
        if (readyDeferred.isCompleted) {
            readyDeferred = CompletableDeferred()
        }

        val ws = connection.openMuxWebSocket(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (activeSocket.get() !== webSocket) {
                    webSocket.close(1000, "superseded")
                    return
                }
                val openEvents = DshProtocol.encodeMuxOpen(
                    streamId = eventsId,
                    endpoint = DshProtocol.HOST_EVENTS_ENDPOINT,
                    args = buildJsonObject {}
                )
                webSocket.send(openEvents)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (activeSocket.get() !== webSocket) return
                handleIncomingText(text, eventsId)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (activeSocket.get() !== webSocket) return
                handleLinkLost(IOException("DSH mux closed ($code): $reason"), unauthorized = false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (activeSocket.get() !== webSocket) return
                val unauthorized = response?.code == 401 || response?.code == 403
                handleLinkLost(t, unauthorized = unauthorized)
            }
        })
        activeSocket.set(ws)
    }

    private fun handleIncomingText(text: String, expectedEventsId: String) {
        val frame = try {
            DshProtocol.decodeMuxFrame(text)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed mux frame: ${e.message}")
            return
        }

        if (frame.streamId == expectedEventsId) {
            when (frame) {
                is DshMuxFrame.Item -> handleHostEventItem(frame.value)
                is DshMuxFrame.End -> handleLinkLost(IOException("Host \$events stream ended"), unauthorized = false)
                is DshMuxFrame.Error -> handleLinkLost(
                    DshRemoteException(frame.code, frame.message, frame.details),
                    unauthorized = false
                )
            }
            return
        }

        val ch = streams[frame.streamId] ?: return
        when (frame) {
            is DshMuxFrame.Item -> ch.trySend(frame.value)
            is DshMuxFrame.End -> {
                streams.remove(frame.streamId)
                ch.close()
            }
            is DshMuxFrame.Error -> {
                streams.remove(frame.streamId)
                ch.close(DshRemoteException(frame.code, frame.message, frame.details))
            }
        }
    }

    private fun handleHostEventItem(value: JsonElement) {
        val event = runCatching { DshProtocol.decodeHostEvent(value) }.getOrNull() ?: return
        when (event) {
            is DshHostEvent.Ready -> {
                retryAttempt.set(0)
                val gen = Generation(
                    number = generationSeq.incrementAndGet(),
                    clientId = event.clientId,
                    hostHome = event.hostHome
                )
                _pendingWaterfalls.value = emptyMap()
                _generation.value = gen
                _state.value = ConnectionState.CONNECTED
                if (!readyDeferred.isCompleted) {
                    readyDeferred.complete(gen)
                }
                _hostEvents.tryEmit(event)
            }
            is DshHostEvent.Waterfall -> {
                _pendingWaterfalls.value = _pendingWaterfalls.value + (event.eventId to event)
                _hostEvents.tryEmit(event)
            }
            is DshHostEvent.Cancel -> {
                _pendingWaterfalls.value = _pendingWaterfalls.value - event.eventId
                _hostEvents.tryEmit(event)
            }
            is DshHostEvent.Emit, is DshHostEvent.Unknown -> {
                _hostEvents.tryEmit(event)
            }
        }
    }

    private fun handleLinkLost(cause: Throwable, unauthorized: Boolean) {
        activeSocket.set(null)
        _generation.value = null
        _pendingWaterfalls.value = emptyMap()
        failAllStreams(IOException("DSH mux connection lost", cause))
        if (closed) return

        if (unauthorized) {
            _state.value = ConnectionState.UNAUTHORIZED
            if (!readyDeferred.isCompleted) {
                readyDeferred.completeExceptionally(DshConnection.HttpStatusException(401, "DSH 未鉴权"))
            }
            return
        }

        _state.value = ConnectionState.IDLE
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (closed) return
        val attempt = retryAttempt.getAndIncrement()
        val delayMs = RETRY_DELAYS_MS[attempt.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!closed && _state.value != ConnectionState.CONNECTED) {
                ensureConnecting()
            }
        }
    }

    private fun failAllStreams(cause: Throwable) {
        val keys = streams.keys.toList()
        for (id in keys) {
            streams.remove(id)?.close(cause)
        }
    }

    companion object {
        private const val TAG = "DshMuxClient"
        private val RETRY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L)
    }
}
