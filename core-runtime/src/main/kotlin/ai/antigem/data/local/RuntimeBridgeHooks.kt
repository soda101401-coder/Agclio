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

    // Read-only native RPC probe. No OAuth tokens or credential files.
    data class AgyAuthObservation(val loggedIn: Boolean?, val accountIdentity: String?)
    @Volatile var verifyAgyHubRpc: (String, String, String, Boolean) -> AgyAuthObservation? = { _, _, _, _ -> null }

    @Volatile var agyTasksRunning: () -> Boolean = { true }
    @Volatile var applyAgyRelease: suspend (Context, RuntimeEnvironmentIdentity, Boolean) -> Unit = { _, _, _ ->
        error("AGY release activation hook unavailable")
    }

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
