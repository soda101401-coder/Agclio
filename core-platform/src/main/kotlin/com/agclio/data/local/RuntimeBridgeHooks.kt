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

    /** Native worker identity retained for voice lifecycle/receipt matching, not UI admission. */
    data class PhoneFocusScope(
        val profile: String, val provider: String, val thread: String, val runtime: String, val generation: String,
    )
    /** Exact native browser owner from the authenticated Rust browser socket.
     * The App registry chooses a renderer using only this owner; no phone focus. */
    data class BrowserSessionOwner(
        val profile: String, val provider: String, val runtimeId: String,
        val conversationId: String, val generation: String, val bridgeGeneration: String = "",
    )
    /** Explicit renderer lease supplied by Rust's verified Dev preview route. */
    data class BrowserDevLease(val id: String, val revision: Long)
    // Real bound Android listener; absent until the host has a usable authenticated endpoint.
    @Volatile var browserMcpEndpoint: (() -> org.json.JSONObject?)? = null
    // Native AGY keeps the already authorized main-screen compatibility transport.
    @Volatile var agyPhoneMcpEndpoint: (() -> org.json.JSONObject?)? = null
    @Volatile var browserToolCatalog: (suspend (Context) -> org.json.JSONArray)? = null
    @Volatile var executeBrowserTool: (suspend (BrowserSessionOwner, String, String, org.json.JSONObject, BrowserDevLease?) -> org.json.JSONObject)? = null
    @Volatile var retireBrowserHost: (suspend (String) -> Unit)? = null

    data class SessionHostReceipt(val result: org.json.JSONObject, val releaseIfUnclaimed: suspend () -> Unit = {})
    @Volatile var executeSessionHostCapability: suspend (Context, org.json.JSONObject) -> SessionHostReceipt = { _, _ ->
        throw java.io.IOException("Platform host capability is not registered")
    }
    @Volatile var serveVideoExportJobs: suspend (Context, RustLocalBridge.Session) -> Unit = { _, _ -> }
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
