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
class DshMuxClient internal constructor(
    private val openWebSocket: (WebSocketListener) -> WebSocket,
    private val scope: CoroutineScope,
) {
    constructor(
        connection: DshConnection,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(connection::openMuxWebSocket, scope)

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

    private val socketLock = Any()
    private val activeSocket = AtomicReference<WebSocket?>(null)
    private val streams = ConcurrentHashMap<String, Channel<JsonElement>>()
    private val generationSeq = AtomicInteger(0)
    private val retryAttempt = AtomicInteger(0)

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

    /** A failed initial handshake has no installed owner to cancel its reconnect loop. */
    internal suspend fun awaitInitialReady(timeoutMs: Long = 15_000L): Generation {
        var ready = false
        try {
            return awaitReady(timeoutMs).also { ready = true }
        } finally {
            if (!ready) close(abort = true)
        }
    }

    /** Opens a logical mux stream on the active ready generation. */
    suspend fun openStream(endpoint: String, args: JsonObject = buildJsonObject {}): StreamHandle {
        val generation = awaitReady()
        val streamId = UUID.randomUUID().toString()
        val channel = Channel<JsonElement>(capacity = Channel.UNLIMITED)
        val socket = synchronized(socketLock) {
            if (closed || _generation.value !== generation) throw IOException("DSH mux generation changed")
            val current = activeSocket.get() ?: throw IOException("DSH mux WebSocket not connected")
            streams[streamId] = channel
            current
        }

        val frame = DshProtocol.encodeMuxOpen(streamId, endpoint, args)
        if (!socket.send(frame)) {
            streams.remove(streamId)
            val err = IOException("Failed to send mux open frame for $endpoint")
            channel.close(err)
            throw err
        }

        return StreamHandle(streamId, channel) {
            if (streams.remove(streamId) != null) {
                runCatching { socket.send(DshProtocol.encodeMuxCancel(streamId)) }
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

    /**
     * Immediately triggers a reconnect when returning to foreground so the UI does not
     * wait out the exponential backoff timer after Android pauses background sockets.
     */
    fun reconnectNow() {
        if (closed || _state.value == ConnectionState.CONNECTED || _state.value == ConnectionState.UNAUTHORIZED) return
        reconnectJob?.cancel()
        reconnectJob = null
        retryAttempt.set(0)
        ensureConnecting()
    }

    fun close() = close(abort = false)

    internal fun abortInitialHandshake() = close(abort = true)

    private fun close(abort: Boolean) {
        val oldSocket = synchronized(socketLock) {
            if (closed) return
            closed = true
            reconnectJob?.cancel()
            _state.value = ConnectionState.CLOSED
            _pendingWaterfalls.value = emptyMap()
            _generation.value = null
            activeSocket.getAndSet(null)
        }
        val err = IOException("DshMuxClient closed")
        if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(err)
        failAllStreams(err)
        if (abort) oldSocket?.cancel() else oldSocket?.close(1000, "closed")
    }

    private fun isCurrentSocket(webSocket: WebSocket): Boolean = synchronized(socketLock) {
        activeSocket.get() === webSocket
    }

    private fun ensureConnecting() {
        val eventsId = UUID.randomUUID().toString()
        synchronized(socketLock) {
            if (closed || activeSocket.get() != null || _state.value == ConnectionState.CONNECTING ||
                _state.value == ConnectionState.UNAUTHORIZED) return

            _state.value = ConnectionState.CONNECTING
            if (readyDeferred.isCompleted) {
                readyDeferred = CompletableDeferred()
            }

            try {
                val ws = openWebSocket(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!isCurrentSocket(webSocket)) {
                            webSocket.close(1000, "superseded")
                            return
                        }
                        val openEvents = DshProtocol.encodeMuxOpen(
                            streamId = eventsId,
                            endpoint = DshProtocol.HOST_EVENTS_ENDPOINT,
                            args = buildJsonObject {}
                        )
                        if (!webSocket.send(openEvents)) {
                            handleLinkLost(IOException("DSH events subscription failed"), false, webSocket)
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!isCurrentSocket(webSocket)) return
                        handleIncomingText(webSocket, text, eventsId)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        // Never echo 1005/1006/1015 or >123-byte reason strings which OkHttp rejects.
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (!isCurrentSocket(webSocket)) return
                        val unauthorized = code == 1008 || code == 4401 || code == 4403
                        handleLinkLost(IOException("DSH mux closed ($code): $reason"), unauthorized = unauthorized, expectedSocket = webSocket)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!isCurrentSocket(webSocket)) return
                        val unauthorized = response?.code == 401 || response?.code == 403
                        handleLinkLost(t, unauthorized = unauthorized, expectedSocket = webSocket)
                    }
                })
                activeSocket.set(ws)
            } catch (t: Exception) {
                _state.value = ConnectionState.IDLE
                scheduleReconnect()
            }
        }
    }

    private fun handleIncomingText(webSocket: WebSocket, text: String, expectedEventsId: String) {
        val frame = try {
            DshProtocol.decodeMuxFrame(text)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed mux frame: ${e.message}")
            return
        }

        if (frame.streamId == expectedEventsId) {
            when (frame) {
                is DshMuxFrame.Item -> synchronized(socketLock) {
                    if (!closed && activeSocket.get() === webSocket) handleHostEventItem(frame.value)
                }
                is DshMuxFrame.End -> handleLinkLost(IOException("Host \$events stream ended"), unauthorized = false, expectedSocket = webSocket)
                is DshMuxFrame.Error -> handleLinkLost(
                    DshRemoteException(frame.code, frame.message, frame.details),
                    unauthorized = false,
                    expectedSocket = webSocket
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
            }
            is DshHostEvent.Waterfall -> _pendingWaterfalls.value += (event.eventId to event)
            is DshHostEvent.Cancel -> _pendingWaterfalls.value -= event.eventId
            is DshHostEvent.Emit, is DshHostEvent.Unknown -> Unit
        }
        _hostEvents.tryEmit(event)
    }

    private fun handleLinkLost(cause: Throwable, unauthorized: Boolean, expectedSocket: WebSocket) {
        val failed = synchronized(socketLock) {
            if (closed || activeSocket.get() !== expectedSocket) return
            activeSocket.set(null)
            _generation.value = null
            _pendingWaterfalls.value = emptyMap()
            val previous = streams.values.toList()
            streams.clear()
            if (readyDeferred.isCompleted) readyDeferred = CompletableDeferred()
            if (unauthorized) {
                _state.value = ConnectionState.UNAUTHORIZED
                readyDeferred.completeExceptionally(DshConnection.HttpStatusException(401, "DSH 未鉴权"))
            } else {
                _state.value = ConnectionState.IDLE
                scheduleReconnect()
            }
            previous
        }
        expectedSocket.close(1000, "link lost")
        val error = IOException("DSH mux connection lost", cause)
        failed.forEach { it.close(error) }
    }

    private fun scheduleReconnect() {
        if (closed) return
        val attempt = retryAttempt.getAndIncrement()
        val ceilingMs = RETRY_DELAYS_MS[attempt.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        val delayMs = kotlin.random.Random.nextLong(100L, ceilingMs + 1L)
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
