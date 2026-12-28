
package com.agclio.data.local

import com.agclio.data.automation.AndroidAutomation
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.background.ExperimentalPhoneAutomation
import com.agclio.data.automation.background.ExperimentalPhoneOwner
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.automation.background.PhoneDisplayTurnBinding
import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "AndroidPhoneHost"

/** The main process holds the socket only while local phone control is available. */
internal suspend fun maintainPhoneSocket(context: Context, session: RustLocalBridge.Session) {
    val prefs = AuthPreferences.getInstance(context)
    combine(
        AutomationControl.accessibilityRunning,
        AutomationControl.status,
        AgentPersistentStorage.observeActiveProfile(context),
        prefs.observeRemoteMode(),
        prefs.observeBridgeEndpoints(),
    ) { running, status, profile, _, _ ->
        profile?.takeIf {
            running && status.state == AutomationControl.State.READY &&
                !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()
        }
    }.distinctUntilChanged().collectLatest { profile ->
        if (profile == null) return@collectLatest
        var backoff = 250L
        while (currentCoroutineContext().isActive && LocalServerManager.isCurrentRustHost(session)) {
            val start = SystemClock.elapsedRealtime()
            try {
                connectPhone(context, session, profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Phone channel unavailable (${failure.javaClass.simpleName})")
            }
            if (SystemClock.elapsedRealtime() - start > 30_000) backoff = 250L
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(10_000)
        }
    }
}

private suspend fun connectPhone(context: Context, session: RustLocalBridge.Session, profile: String) = coroutineScope {
    val start = SystemClock.elapsedRealtime()
    val ticket = session.phoneTicket(profile).getString("ticket")
    if (!currentCoroutineContext().isActive || !LocalServerManager.isCurrentRustHost(session)) return@coroutineScope
    val catalog = AndroidAutomation.phoneTools().toString()
    val request = Request.Builder().url(session.baseUrl + "/api/local/phone/ws")
        .header(session.authHeaderName, "1").header("X-Agclio-Phone-Ticket", ticket).build()
    val disconnected = CompletableDeferred<Unit>()
    val commands = Channel<String>(1)
    val scope = currentCoroutineContext()
    fun live() = scope.isActive && !disconnected.isCompleted &&
        LocalServerManager.isCurrentRustHost(session) && !AuthPreferences.currentRemoteMode &&
        AgentPersistentStorage.configuredProfile(context) == profile &&
        AndroidAutomation.phoneControlReady()
    val socket = RustLocalBridge.localWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!live() || !webSocket.send(catalog)) disconnected.complete(Unit)
            else Log.d(TAG, "connectMs=${SystemClock.elapsedRealtime() - start}")
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!commands.trySend(text).isSuccess) disconnected.complete(Unit)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { disconnected.complete(Unit) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { disconnected.complete(Unit) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { disconnected.complete(Unit) }
    })
    val displayTurns = PhoneDisplayTurnBinding()
    val worker = launch {
        try {
            var lastId = 0L
            for (raw in commands) {
                val command = JSONObject(raw)
                val id = command.getLong("id")
                if (id != lastId + 1 || !live()) break
                lastId = id
                val sent = withTimeoutOrNull(145_000L) {
                    executePhone(context, profile, socket, id, command.getJSONObject("request"), displayTurns, ::live)
                }
                if (sent != true) break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Phone channel interrupted (${failure.javaClass.simpleName})")
        } finally {
            disconnected.complete(Unit)
        }
    }
    try {
        disconnected.await()
    } finally {
        socket.cancel()
        worker.cancel()
        commands.cancel()
    }
}

private suspend fun executePhone(
    context: Context, profile: String, socket: WebSocket, id: Long, request: JSONObject,
    displayTurns: PhoneDisplayTurnBinding, live: () -> Boolean,
): Boolean {
    val start = SystemClock.elapsedRealtime()
    val intent = request.getJSONObject("intent")
    val thread = request.getString("conversationId")
    val provider = request.getString("provider")
    val turn = intent.getString("turnId")
    val tool = intent.getString("tool")
    val owner = RuntimeBridgeHooks.PhoneFocusScope(profile, provider, thread,
        request.getString("runtimeId"), intent.optString("generation"))
    val focus = RuntimeBridgeHooks.selectedPhoneFocus()
    val mode = ExperimentalPhoneSession.modeGeneration
    val experimental = ExperimentalPhoneSession.enabled
    val displayOwner = ExperimentalPhoneOwner(profile, provider, thread, owner.runtime, owner.generation, turn)
    // The authenticated Rust socket already owns this precise runtime, generation and
    // active turn. Disconnect revokes in-flight work; do not wait for a UI snapshot.
    fun ownerAdmitted() = live() && RuntimeBridgeHooks.selectedPhoneFocus() === focus && focus?.invoke(owner) == true
    fun admitted() = ownerAdmitted() && ExperimentalPhoneSession.modeGeneration == mode
    var jpeg: ByteArray? = null
    val result = try {
        check(request.getString("profile") == profile &&
            request.getString("kind") == "androidPhone" && turn.isNotBlank() && admitted())
        val readScope = if (tool == "android_get_ui_tree") {
            val epoch = checkNotNull(AutomationControl.automaticUiReadGeneration(context))
            val checkRead = { admitted() && AutomationControl.automaticUiReadGeneration(context) == epoch }
            checkRead
        } else null
        check(displayTurns.bind(displayOwner, mode)) { "Display mode changed for this turn." }
        val arguments = intent.getJSONObject("args")
        (if (experimental) {
            val display = ExperimentalPhoneSession.current()
            if (display == null) ExperimentalPhoneAutomation.unavailable()
            else ExperimentalPhoneAutomation.call(context, tool, arguments, displayOwner, display, ::admitted) { jpeg = it }
        } else AndroidAutomation.call(context, tool, arguments, readScope, ::admitted) { jpeg = it })
            .also {
                // Native launch failure can revoke its display generation. Preserve that real
                // error for the still-authorized owner, never a result from a stale display.
                check(if (experimental && it.optBoolean("isError")) ownerAdmitted() else admitted())
            }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        jpeg = null
        JSONObject().put("isError", true).put("content", JSONArray().put(JSONObject()
            .put("type", "text").put("text", "Phone scope changed or outcome unknown. Stop and do not replay.")))
    }
    if (!live()) return false
    val header = result.put("id", id).toString()
    val image = jpeg?.takeUnless { result.optBoolean("isError") }
    val sent = if (image == null) socket.send(header) else {
        val bytes = header.toByteArray()
        socket.send(Buffer().writeInt(bytes.size).write(bytes).write(image).readByteString())
    }
    Log.d(TAG, "hostMs=${SystemClock.elapsedRealtime() - start} jpegBytes=${image?.size ?: 0} sent=$sent")
    return sent
}
