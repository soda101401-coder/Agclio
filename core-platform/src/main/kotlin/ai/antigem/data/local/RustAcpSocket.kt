package ai.antigem.data.local

import android.content.Context
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/** One authenticated Rust-supervised ACP stdio connection. */
class RustAcpSocket private constructor(
    private val host: RustLocalBridge.Session,
    private val ticket: RuntimeEnvironments.SupervisedTicket,
) {
    private data class Frame(val text: String, val diagnostic: Boolean = false)
    private val frames = Channel<Frame>(32)
    private val opened = CompletableDeferred<Unit>()
    @Volatile private var closed = false
    @Volatile private var reason: String? = null
    private lateinit var socket: WebSocket

    val isOpen: Boolean get() = !closed && host.isAlive && opened.isCompleted

    fun send(message: String) {
        if (!isOpen || !socket.send(message)) throw EOFException("ACP connection is closed")
    }


    suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String? {
        for (frame in frames) {
            if (frame.diagnostic) onDiagnostic(frame.text) else onMessage(frame.text)
        }
        return reason
    }

    fun close(force: Boolean) {
        finish(null)
        if (force || !socket.close(1000, null)) socket.cancel()
    }

    @Synchronized
    private fun finish(message: String?) {
        if (closed) return
        closed = true
        reason = message
        opened.completeExceptionally(IOException(message ?: "ACP connection is closed"))
        frames.close()
        try {
            ticket.watchUntilReaped(host, "acp-stdio-lease")
        } catch (_: Exception) {
            ticket.close()
        }
    }

    private fun deliver(frame: Frame) {
        // Bound outstanding frames without dropping native events.
        runBlocking {
            try {
                frames.send(frame)
            } catch (_: ClosedSendChannelException) {
                // The Kotlin client already closed this connection.
            }
        }
    }

    private fun connect(launch: String) {
        val request = Request.Builder().url(host.baseUrl + "/api/local/acp/socket")
            .header(host.authHeaderName, "1").build()
        socket = RustLocalBridge.healthClient.newWebSocket(request, object : WebSocketListener() {
            private var initialRequest: String? = launch

            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@RustAcpSocket) {
                    val request = initialRequest ?: return
                    initialRequest = null
                    if (closed) return
                    try {
                        ticket.arm()
                        check(webSocket.send(request)) { "ACP launch request could not be sent" }
                    } catch (failure: Exception) {
                        finish(failure.message ?: "ACP launch failed")
                        webSocket.cancel()
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!opened.isCompleted && text == "AGCLIO_ACP_READY") {
                    opened.complete(Unit)
                } else {
                    deliver(Frame(text))
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) =
                deliver(Frame(bytes.utf8().trimEnd('\r'), diagnostic = true))

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                finish(reason.ifBlank { null })
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                initialRequest = null
                finish(t.message?.takeIf { it.isNotBlank() } ?: "ACP host connection failed")
            }
        })
    }

    companion object {
        suspend fun open(context: Context, runtime: RuntimeEnvironment, request: RuntimeLaunchRequest,
            accountMutation: Boolean = false, sharedWorkspace: String? = null): RustAcpSocket =
            withContext(Dispatchers.IO) {
                val host = LocalServerManager.ensureRustHost(context)
                check("acp-owned-connection-v1" in host.capabilities) { "Rust Host 不支持 ACP 连接初始化。" }
                val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
                val connection = try {
                    val plan = runtime.buildLaunchPlan(request)
                    val launch = JSONObject().put("execution_id", ticket.executionId)
                        .put("runtime_id", runtime.id)
                        .put("shared_workspace", sharedWorkspace)
                        .put("argv", JSONArray(listOf(plan.executable) + plan.args.drop(1)))
                        .put("cwd", plan.cwd)
                        .put("env", JSONObject(plan.environment.associate {
                            it.substringBefore('=') to it.substringAfter('=')
                        }))
                    if (accountMutation) launch.put("account_mutation", true)
                    RustAcpSocket(host, ticket).also { it.connect(launch.toString()) }
                } catch (failure: Exception) {
                    ticket.close()
                    throw failure
                }
                try {
                    withTimeout(12_000) { connection.opened.await() }
                    connection
                } catch (failure: Exception) {
                    connection.close(force = true)
                    throw failure
                }
            }
    }
}
