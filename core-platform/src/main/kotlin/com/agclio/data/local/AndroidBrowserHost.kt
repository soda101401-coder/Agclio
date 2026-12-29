package com.agclio.data.local

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

private const val TAG = "AndroidBrowserHost"

private sealed interface BrowserHostEvent {
    data class Frame(val text: String) : BrowserHostEvent
    data class Completed(val completion: BrowserSocketExecutor.Completion) : BrowserHostEvent
}

/** A separate main-process browser connection for the real Rust host. It is
 * independent of device accessibility, phone focus and the foreground screen. */
internal suspend fun maintainBrowserSocket(context: Context, session: RustLocalBridge.Session) {
    if ("android-browser-tools-v1" !in session.capabilities) return
    val catalog = RuntimeBridgeHooks.browserToolCatalog ?: return
    val execute = RuntimeBridgeHooks.executeBrowserTool ?: return
    val prefs = AuthPreferences.getInstance(context)
    combine(
        AgentPersistentStorage.observeActiveProfile(context),
        prefs.observeRemoteMode(),
        prefs.observeBridgeEndpoints(),
    ) { profile, _, _ ->
        profile?.takeIf { !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() }
    }.distinctUntilChanged().collectLatest { profile ->
        if (profile == null) return@collectLatest
        var backoff = 250L
        while (currentCoroutineContext().isActive && LocalServerManager.isCurrentRustHost(session)) {
            val start = SystemClock.elapsedRealtime()
            try {
                connectBrowser(context, session, profile, catalog(context).toString(), execute)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Browser channel unavailable (" + failure.javaClass.simpleName + ")")
            }
            if (SystemClock.elapsedRealtime() - start > 30_000) backoff = 250L
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(10_000)
        }
    }
}

private suspend fun connectBrowser(
    context: Context,
    session: RustLocalBridge.Session,
    profile: String,
    catalog: String,
    execute: suspend (RuntimeBridgeHooks.BrowserSessionOwner, String, String, JSONObject, RuntimeBridgeHooks.BrowserDevLease?) -> JSONObject,
) = coroutineScope {
    val disconnected = CompletableDeferred<Unit>()
    val events = Channel<BrowserHostEvent>(64)
    val scope = currentCoroutineContext()
    fun live() = scope.isActive && !disconnected.isCompleted &&
        LocalServerManager.isCurrentRustHost(session) && !AuthPreferences.currentRemoteMode &&
        AgentPersistentStorage.configuredProfile(context) == profile &&
        RuntimeBridgeHooks.executeBrowserTool === execute

    val ticket = runInterruptible(Dispatchers.IO) { session.browserTicket(profile).getString("ticket") }
    if (!live()) return@coroutineScope
    val request = Request.Builder().url(session.baseUrl + "/api/local/browser/ws")
        .header(session.authHeaderName, "1").header("X-Agclio-Browser-Ticket", ticket)
        .header("X-Agclio-Browser-Cancel-Receipt", "1").build()
    val socket = RustLocalBridge.browserWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!live() || !webSocket.send(catalog)) disconnected.complete(Unit)
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!events.trySend(BrowserHostEvent.Frame(text)).isSuccess) disconnected.complete(Unit)
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { disconnected.complete(Unit) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { disconnected.complete(Unit) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { disconnected.complete(Unit) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { disconnected.complete(Unit) }
    })
    val worker = launch {
        val wire = BrowserSocketWire(profile, session.generation)
        val executor = BrowserSocketExecutor(this, execute) { result ->
            if (!events.trySend(BrowserHostEvent.Completed(result)).isSuccess) disconnected.complete(Unit)
        }
        try {
            for (event in events) {
                if (!live()) break
                when (event) {
                    is BrowserHostEvent.Frame -> when (val frame = wire.read(event.text)) {
                        is BrowserSocketWire.Command -> executor.start(frame)
                        is BrowserSocketWire.Cancel -> executor.cancel(frame.id)
                    }
                    is BrowserHostEvent.Completed -> {
                        val completion = event.completion
                        executor.settle(completion.command.id)
                        val reply = wire.reply(completion.command, completion.result ?: browserUnknownOutcome())
                        if (reply != null && (!live() || !socket.send(reply))) break
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Browser channel interrupted (" + failure.javaClass.simpleName + ")")
        } finally {
            executor.cancelAll()
            disconnected.complete(Unit)
        }
    }
    try {
        disconnected.await()
    } finally {
        // Rust removes the native turn lease by closing this link. Cancellation
        // propagates to the executing renderer immediately; no replay or focus fallback.
        socket.cancel()
        worker.cancel()
        events.cancel()
    }
}
