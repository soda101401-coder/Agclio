
package com.agclio.data.local

import com.agclio.data.appfunctions.AppFunctionsController
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AndroidAutomation
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.background.ExperimentalPhoneAutomation
import com.agclio.data.automation.background.ExperimentalPhoneOwner
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.automation.background.PhoneDisplayTurnBinding
import com.agclio.data.automation.background.controlAgentDisplay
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
    val accessibilityReady = combine(AutomationControl.accessibilityRunning, AutomationControl.status) { running, status ->
        running && status.state == AutomationControl.State.READY
    }
    phoneDeviceHostProfile(observeDeviceHostProfile(context, session), accessibilityReady).collectLatest { profile ->
        if (profile == null) return@collectLatest
        var backoff = 250L
        // Ownership loss normally cancels this collector immediately. If a fast
        // status transition is conflated, keep the existing reconnect path alive.
        while (currentCoroutineContext().isActive && !session.processExited) {
            val start = SystemClock.elapsedRealtime()
            try {
                if (LocalServerManager.isCurrentRustHost(session)) connectPhone(context, session, profile)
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
            ExperimentalPhoneSession.disconnectAgent(displayTurns)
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
    val mode = ExperimentalPhoneSession.modeGeneration
    val experimental = ExperimentalPhoneSession.enabled
    val displayOwner = ExperimentalPhoneOwner(profile, provider, thread,
        request.getString("runtimeId"), intent.optString("generation"), turn)
    // The authenticated Rust socket already owns this precise runtime, generation and
    // active turn. A conversation need not remain selected in the Android UI;
    // the same authenticated socket serves both main-screen and background work.
    fun ownerAdmitted() = live()
    fun admitted() = ownerAdmitted() && ExperimentalPhoneSession.modeGeneration == mode &&
        ExperimentalPhoneSession.enabled == experimental
    var jpeg: ByteArray? = null
    val result = executePhoneTool(
        requestMatches = { request.getString("profile") == profile &&
            request.getString("kind") == "androidPhone" && turn.isNotBlank() },
        tool = tool, experimental = experimental,
        ownerAdmitted = ::ownerAdmitted, admitted = ::admitted,
        currentDisplay = ExperimentalPhoneSession::current,
        unavailable = ExperimentalPhoneAutomation::unavailable,
        readEpoch = { AutomationControl.automaticUiReadGeneration(context) },
        bindDisplay = { displayTurns.bind(displayOwner, mode) },
        displayAccess = { ExperimentalPhoneSession.agentLease?.belongsTo(displayTurns, displayOwner) != false },
        displayCommand = {
            controlAgentDisplay(context, intent.getJSONObject("args"), displayTurns, displayOwner, mode, live)
        },
        secondary = { display ->
            ExperimentalPhoneAutomation.call(context, tool, intent.getJSONObject("args"), displayOwner, display, ::admitted) { jpeg = it }
        },
        foreground = { readScope ->
            val args = intent.getJSONObject("args")
            if (tool.startsWith("app_functions_")) callAppFunction(context, tool, args, ::admitted)
            else AndroidAutomation.call(context, tool, args, readScope, ::admitted) { jpeg = it }
        },
    )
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

private suspend fun callAppFunction(
    context: Context, tool: String, args: JSONObject, admitted: () -> Boolean,
): JSONObject {
    val service = AutomationAccessibilityService.instance
        ?: return AndroidAutomation.error("Phone control is unavailable. No action was dispatched.")
    return AutomationControl.execute(service, tool, admitted) { checkActive, epoch ->
        fun current() = admitted() && !ExperimentalPhoneSession.enabled &&
            AutomationAccessibilityService.instance === service &&
            AutomationControl.foregroundReadGeneration(service) == epoch
        if (!current()) return@execute AndroidAutomation.error("Unlock the main display. No action was dispatched.")
        val result = AppFunctionsController.call(context, tool, args, ::current)
        checkActive()
        if (current()) result else AndroidAutomation.error("AppFunction outcome unknown. Stop and do not replay.")
    }
}

/** Distinguish an unavailable screen before dispatch from an unconfirmed dispatched call.
 * The authenticated socket and selected host owner must still agree for every receipt.
 */
internal suspend fun executePhoneTool(
    requestMatches: () -> Boolean, tool: String, experimental: Boolean,
    ownerAdmitted: () -> Boolean, admitted: () -> Boolean,
    currentDisplay: () -> ExperimentalPhoneSession.Scope?, unavailable: () -> JSONObject,
    readEpoch: () -> Long?, bindDisplay: () -> Boolean,
    secondary: suspend (ExperimentalPhoneSession.Scope) -> JSONObject,
    foreground: suspend ((() -> Boolean)?) -> JSONObject,
    displayAccess: () -> Boolean = { true },
    displayCommand: (suspend () -> JSONObject)? = null,
): JSONObject {
    fun failed(message: String) = JSONObject().put("isError", true).put("content",
        JSONArray().put(JSONObject().put("type", "text").put("text", message)))
    var dispatched = false
    val unknown = "Phone scope changed or outcome unknown. Stop and do not replay."
    return try {
        if (!requestMatches()) return failed("Phone request scope is invalid. No action was dispatched.")
        if (!ownerAdmitted()) return failed("Phone control owner is no longer active. No action was dispatched.")
        if (!admitted()) return failed("Phone display mode changed. No action was dispatched.")
        if (!displayAccess()) return failed("Independent display in use by another session. No action was dispatched.")
        // Selection must work with no display yet. A successful transition changes the old
        // mode guard by design, so the command verifies its own new generation under the lock.
        if (tool == "android_display") {
            if (displayCommand == null) return failed("Display management unavailable. No action was dispatched.")
            dispatched = true
            val result = displayCommand()
            return if (ownerAdmitted()) result else failed(unknown)
        }
        if (experimental && (tool.startsWith("app_functions_") || tool == "android_annotate")) {
            return failed("This tool requires main display mode. No action was dispatched.")
        }
        // Startup failures already carry the native display error. Do not make this
        // depend on a main-screen read epoch or bind a turn that did not dispatch.
        val display = if (experimental) currentDisplay() else null
        if (experimental && display == null) {
            val result = unavailable()
            return if (ownerAdmitted()) result else failed("Phone control owner is no longer active. No action was dispatched.")
        }
        val readScope: (() -> Boolean)? = if (!experimental && tool == "android_get_ui_tree") {
            val epoch = readEpoch() ?: return failed("Automatic foreground UI access is unavailable. Unlock the phone and check Phone Control. No action was dispatched.")
            val checkRead = { admitted() && readEpoch() == epoch }
            checkRead
        } else null
        if (!admitted()) return failed("Phone scope changed before dispatch. No action was dispatched.")
        if (!bindDisplay()) return failed("Display mode changed for this turn. No action was dispatched. Start a new turn before operating the selected display.")
        dispatched = true
        val result = if (display != null) secondary(display) else foreground(readScope)
        // Native launch failure can revoke its display generation. Preserve that real
        // error only for the still-authorized owner; never publish a stale success.
        if (if (experimental && result.optBoolean("isError")) ownerAdmitted() else admitted()) result
        else failed(unknown)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        failed(if (dispatched) unknown else "Phone request could not be prepared. No action was dispatched.")
    }
}
