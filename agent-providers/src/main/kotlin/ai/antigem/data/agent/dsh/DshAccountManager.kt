package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountLinks
import ai.antigem.protocol.dsh.DshAccountProfile
import ai.antigem.protocol.dsh.DshAccountStatus
import ai.antigem.protocol.dsh.DshAccountView
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshSignInErrorCode
import ai.antigem.protocol.dsh.DshSignInPhase
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Manages DeepSeek Official Account OAuth sign-in (`account/*` namespace) on the
 * on-device `dsh web` host.
 *
 * Flow (zero external API key required — supports WeChat, Phone/SMS, and Password
 * login on `platform.deepseek.com`):
 * 1. `startSignIn()` calls `account/startSignIn(callbackOrigin = http://127.0.0.1:<port>, loginSource = "web")`.
 * 2. `account/watch` transitions `initializing -> waiting-browser` with `authorizeUrl`.
 * 3. App opens `authorizeUrl` in the system browser / Custom Tab (RFC 8252).
 * 4. User signs in via WeChat / Phone / Password -> browser redirects to `127.0.0.1:<port>/oauth/callback`.
 * 5. Host exchanges PKCE code and saves grant -> `exchanging -> committing -> succeeded + credential-stored`.
 * 6. Manager invokes `session/initializeDefaultModel()` so `deepseek-account` models work immediately,
 *    then loads [DshAccountProfile] and [DshAccountBalance].
 */
class DshAccountManager(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val browserOpener: (Context, String) -> Boolean = ::openSystemBrowser
) {
    enum class Phase {
        UNKNOWN,
        SIGNED_OUT,
        SIGNING_IN,
        SIGNED_IN,
        UNSUPPORTED
    }

    enum class SignInStage {
        PREPARING,
        WAITING_BROWSER,
        FINISHING
    }

    data class State(
        val phase: Phase = Phase.UNKNOWN,
        val stage: SignInStage? = null,
        val attemptId: String? = null,
        val authorizeUrl: String? = null,
        val browserOpened: Boolean = false,
        val profile: DshAccountProfile? = null,
        val balance: DshAccountBalance? = null,
        val links: DshAccountLinks? = null,
        val error: String? = null,
        val connected: Boolean = false
    ) {
        val signedIn: Boolean get() = phase == Phase.SIGNED_IN
        val signingIn: Boolean get() = phase == Phase.SIGNING_IN
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var rpc: DshRpcClient? = null

    @Volatile
    private var callbackOrigin: String? = null

    @Volatile
    private var watchJob: Job? = null

    @Volatile
    private var openedAttemptId: String? = null

    @Volatile
    private var initializedForSignedIn = false

    /** Binds to a connected [DshRpcClient] and begins watching `account/watch`. */
    fun attach(client: DshRpcClient, loopbackCallbackOrigin: String?) {
        detach()
        rpc = client
        callbackOrigin = loopbackCallbackOrigin
        _state.value = _state.value.copy(connected = true, error = null)

        watchJob = scope.launch {
            try {
                applyView(client.getAccountState())
            } catch (e: DshRemoteException) {
                if (isUnsupportedAccountService(e)) {
                    _state.value = State(phase = Phase.UNSUPPORTED, connected = true)
                    return@launch
                }
                _state.value = _state.value.copy(error = e.remoteMessage)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "Initial account/getState failed: ${e.message}")
            }

            try {
                client.watchAccount().collect { view ->
                    applyView(view)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: DshRemoteException) {
                if (isUnsupportedAccountService(e)) {
                    _state.value = State(phase = Phase.UNSUPPORTED, connected = true)
                } else {
                    _state.value = _state.value.copy(error = e.remoteMessage)
                }
            } catch (e: Exception) {
                Log.w(TAG, "account/watch stopped: ${e.message}")
            }
        }
    }

    fun detach() {
        watchJob?.cancel()
        watchJob = null
        rpc = null
        callbackOrigin = null
        openedAttemptId = null
        initializedForSignedIn = false
        _state.value = _state.value.copy(connected = false)
    }

    /**
     * Begins official DeepSeek OAuth sign-in (WeChat / Phone / Password).
     * Automatically opens the authorization URL in the browser once the host provides it.
     */
    suspend fun startSignIn(autoOpenBrowser: Boolean = true): Result<DshAccountView> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 本地引擎尚未连接"))
        val origin = callbackOrigin
            ?: return Result.failure(IllegalStateException("官方账号登录仅支持本机回环引擎 (http://127.0.0.1:<port>)"))

        _state.value = _state.value.copy(
            phase = Phase.SIGNING_IN,
            stage = SignInStage.PREPARING,
            error = null
        )
        return try {
            val view = client.startSignIn(callbackOrigin = origin, loginSource = "web")
            applyView(view, autoOpenBrowser = autoOpenBrowser)
            Result.success(view)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            val msg = (e as? DshRemoteException)?.remoteMessage ?: e.message ?: "启动 DeepSeek 官方登录失败"
            _state.value = _state.value.copy(
                phase = Phase.SIGNED_OUT,
                stage = null,
                error = msg
            )
            Result.failure(e)
        }
    }

    /** Re-opens the current authorization URL in the system browser if the user closed it. */
    fun reopenAuthorizationBrowser(): Boolean {
        val url = _state.value.authorizeUrl ?: return false
        val opened = browserOpener(context, url)
        _state.value = _state.value.copy(browserOpened = opened)
        return opened
    }

    suspend fun cancelSignIn(): Result<Unit> {
        val client = rpc ?: return Result.success(Unit)
        val id = _state.value.attemptId ?: return Result.success(Unit)
        return runCatching {
            val view = client.cancelSignIn(id)
            applyView(view, autoOpenBrowser = false)
        }
    }

    suspend fun signOut(): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 引擎尚未连接"))
        return runCatching {
            val view = client.signOut()
            initializedForSignedIn = false
            applyView(view, autoOpenBrowser = false)
        }
    }

    suspend fun refreshProfileAndBalance() {
        val client = rpc ?: return
        if (!_state.value.signedIn) return
        val profile = runCatching { client.getAccountProfile() }.getOrNull()
        val balance = runCatching { client.getAccountBalance() }.getOrNull()
        _state.value = _state.value.copy(
            profile = profile ?: _state.value.profile,
            balance = balance ?: _state.value.balance
        )
    }

    /** Optional fallback: configure a manual DeepSeek API key in `$DSH_HOME/.credentials.yaml`. */
    suspend fun setApiKey(apiKey: String, ref: String = "DEEPSEEK_API_KEY"): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 引擎尚未连接"))
        return runCatching { client.setProviderKey(apiKey, ref) }
    }

    suspend fun clearApiKey(ref: String = "DEEPSEEK_API_KEY"): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 引擎尚未连接"))
        return runCatching { client.clearProviderKey(ref) }
    }

    private fun applyView(view: DshAccountView, autoOpenBrowser: Boolean = true) {
        val attempt = view.attempt
        val current = _state.value

        if (view.status == DshAccountStatus.CREDENTIAL_STORED) {
            _state.value = current.copy(
                phase = Phase.SIGNED_IN,
                stage = null,
                attemptId = null,
                authorizeUrl = null,
                links = view.links ?: current.links,
                error = null,
                connected = true
            )
            if (!initializedForSignedIn) {
                initializedForSignedIn = true
                scope.launch {
                    val client = rpc ?: return@launch
                    runCatching { client.initializeDefaultModel() }
                    refreshProfileAndBalance()
                }
            }
            return
        }

        if (attempt != null && attempt.phase.isActive) {
            val stage = when (attempt.phase) {
                DshSignInPhase.INITIALIZING -> SignInStage.PREPARING
                DshSignInPhase.WAITING_BROWSER -> SignInStage.WAITING_BROWSER
                DshSignInPhase.EXCHANGING, DshSignInPhase.COMMITTING -> SignInStage.FINISHING
                else -> null
            }
            var browserOpened = current.browserOpened
            val authUrl = attempt.authorizeUrl
            if (autoOpenBrowser &&
                attempt.phase == DshSignInPhase.WAITING_BROWSER &&
                !authUrl.isNullOrBlank() &&
                openedAttemptId != attempt.id
            ) {
                openedAttemptId = attempt.id
                browserOpened = browserOpener(context, authUrl)
            }
            _state.value = current.copy(
                phase = Phase.SIGNING_IN,
                stage = stage,
                attemptId = attempt.id,
                authorizeUrl = authUrl,
                browserOpened = browserOpened,
                links = view.links ?: current.links,
                error = null,
                connected = true
            )
            return
        }

        val failureText = when (attempt?.phase) {
            DshSignInPhase.EXPIRED -> "登录授权已超时，请重试"
            DshSignInPhase.FAILED -> mapErrorCode(attempt.errorCode)
            else -> null
        }
        _state.value = current.copy(
            phase = Phase.SIGNED_OUT,
            stage = null,
            attemptId = null,
            authorizeUrl = null,
            browserOpened = false,
            profile = null,
            balance = null,
            links = view.links ?: current.links,
            error = failureText,
            connected = true
        )
    }

    private fun mapErrorCode(code: DshSignInErrorCode?): String = when (code) {
        DshSignInErrorCode.NO_RESPONSE -> "无法连接 DeepSeek 登录服务，请检查网络"
        DshSignInErrorCode.NETWORK -> "DeepSeek 服务暂时不可用，请稍后重试"
        DshSignInErrorCode.EXPIRED -> "授权已过期，请重新登录"
        DshSignInErrorCode.STORAGE -> "本地凭据保存失败，请重启 DSH 引擎后重试"
        else -> "登录授权未完成，请重试"
    }

    private fun isUnsupportedAccountService(e: DshRemoteException): Boolean =
        e.code.contains("unknown-method", ignoreCase = true) ||
            e.code.contains("not-found", ignoreCase = true)

    companion object {
        private const val TAG = "DshAccountManager"

        fun openSystemBrowser(context: Context, url: String): Boolean = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
