package ai.antigem.data.local

import android.content.Context

/**
 * App-layer runtime hooks registered once in AgclioApplication.onCreate(),
 * decoupling :core-platform from :app's RemoteServerManager and AgyBridgeService.
 */
object RuntimeBridgeHooks {
    data class SessionHostReceipt(val result: org.json.JSONObject, val releaseIfUnclaimed: suspend () -> Unit = {})
    @Volatile var executeSessionHostCapability: suspend (Context, org.json.JSONObject) -> SessionHostReceipt = { _, _ ->
        throw java.io.IOException("Platform host capability is not registered")
    }
    // Read-only native RPC probe. No OAuth tokens or credential files.
    data class AgyAuthObservation(val loggedIn: Boolean?, val accountIdentity: String?)

    @Volatile var agyTasksRunning: (String) -> Boolean = { true }
    @Volatile var notifyLocalStopped: () -> Unit = {}
    @Volatile var remoteAutoStart: (Context) -> Unit = {}
    @Volatile var remoteStart: (Context, Boolean) -> Unit = { _, _ -> }
    @Volatile var remoteStop: () -> Unit = {}
    @Volatile var remoteDisconnect: () -> Unit = {}
    @Volatile var remoteRestart: (Context) -> Unit = {}
    @Volatile var remoteStopCompletely: suspend () -> Unit = {}
    @Volatile var onAppForegroundedRemote: (Context) -> Unit = {}
    @Volatile var evictHttpConnections: () -> Unit = {}
    @Volatile var friendlyError: (Throwable) -> String = { it.message ?: it.javaClass.simpleName }
}
