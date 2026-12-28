package com.agclio.data.local

import android.content.Context

/**
 * App-layer runtime hooks registered once in AgclioApplication.onCreate(),
 * decoupling :core-platform from :app's RemoteServerManager and AgyBridgeService.
 */
object RuntimeBridgeHooks {
    data class NativeMemoryPolicy(val models: List<String>, val writingAgents: Set<String>)
    // The app provides only non-secret opt-in facts. Provider credentials and
    // account settings are never mirrored into the private runtime process.
    @Volatile var readNativeMemoryPolicy: (Context) -> NativeMemoryPolicy? = { null }
    @Volatile var nativeMemoryChanges: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()
    fun confirmedDetachedMemoryPolicy(): NativeMemoryPolicy? = RuntimeSharedBridgeScope.selected.value?.memoryPolicy

    /** Host focus only. Native runtime and turn authority belong to the authenticated Rust socket. */
    @Volatile var phoneFocus: ((provider: String, thread: String) -> Boolean)? = null

    data class SessionHostReceipt(val result: org.json.JSONObject, val releaseIfUnclaimed: suspend () -> Unit = {})
    @Volatile var executeSessionHostCapability: suspend (Context, org.json.JSONObject) -> SessionHostReceipt = { _, _ ->
        throw java.io.IOException("Platform host capability is not registered")
    }
    // Read-only native RPC probe. No OAuth tokens or credential files.
    data class AgyAuthObservation(val loggedIn: Boolean?, val accountIdentity: String?)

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
