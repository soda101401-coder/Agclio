package ai.antigem.data.local

import android.content.Context
import okhttp3.OkHttpClient

/**
 * App-layer runtime hooks registered once in AntiGemApplication.onCreate(),
 * decoupling :core-runtime from :app's RemoteServerManager and AgyBridgeService.
 */
object RuntimeBridgeHooks {
    const val DEFAULT_AGY_BIN = "agy"
    const val DEFAULT_CLAUDE_BIN = "claude"
    const val DEFAULT_OPENCODE_BIN = "opencode"
    const val DEFAULT_CODEX_BIN = "codex"

    // Read-only, native RPC probe; null is unconfirmed, false is logged out.
    // Registered by the app layer to avoid a core-runtime -> core-bridge cycle.
    @Volatile var verifyAgyHubRpc: (String, String, String) -> Boolean? = { _, _, _ -> null }

    @Volatile var fastHttpClient: () -> OkHttpClient = { OkHttpClient() }
    @Volatile var isBridgeOffline: () -> Boolean = { true }
    @Volatile var notifyLocalStopped: () -> Unit = {}
    @Volatile var onBridgeStarted: () -> Unit = {}
    @Volatile var remoteAutoStart: (Context) -> Unit = {}
    @Volatile var remoteStart: (Context, Boolean) -> Unit = { _, _ -> }
    @Volatile var remoteStop: () -> Unit = {}
    @Volatile var remoteDisconnect: () -> Unit = {}
    @Volatile var remoteRestart: (Context) -> Unit = {}
    @Volatile var remoteRestartAndWait: suspend (Context) -> Unit = {}
    @Volatile var remoteStopCompletely: suspend () -> Unit = {}
    @Volatile var friendlyError: (Throwable) -> String = { it.message ?: it.javaClass.simpleName }
    @Volatile var termuxApiBuiltInMethods: () -> Collection<String> = { emptyList() }
}
