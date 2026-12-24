package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountLinks
import ai.antigem.protocol.dsh.DshAccountProfile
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Manages DeepSeek Official Account OAuth sign-in (`account/` methods namespace) on the
 * on-device `dsh web` host.
 *
 * Flow (zero external API key required — supports WeChat, Phone/SMS, and Password
 * login on `platform.deepseek.com`):
 * 1. `startSignIn()` calls `account/startSignIn(callbackOrigin = http://127.0.0.1:<port>, loginSource = "web")`.
 * 2. `account/watch` transitions `initializing -> waiting-browser` with `authorizeUrl`.
 * 3. App opens `authorizeUrl` in the system browser / Custom Tab (RFC 8252).
 * 4. User signs in via WeChat / Phone / Password -> browser redirects to `127.0.0.1:<port>/oauth/callback`.
 * 5. Host exchanges PKCE code and saves grant -> `exchanging -> committing -> succeeded + credential-stored`.
 * 6. Manager asks the host to initialize a default when needed, so `deepseek-account` models work immediately,
 *    then loads [DshAccountProfile] and [DshAccountBalance].
 */
class DshAccountManager(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val browserOpener: (Context, String) -> Boolean = ::openSystemBrowser,
    private val onSignedIn: (() -> Unit)? = null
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
    private var rpc: DshAccountAccess? = null

    @Volatile
    private var callbackOrigin: String? = null

    @Volatile
    private var watchJob: Job? = null

    @Volatile
    private var signInPollJob: Job? = null

    @Volatile
    private var openedAttemptId: String? = null

    @Volatile
    private var initializedForSignedIn = false

    /** Binds to a connected [DshRpcClient] and begins watching `account/watch`. */
    fun attach(client: DshRpcClient, loopbackCallbackOrigin:String?)=attachAccess(LegacyDshAccountAccess(client),loopbackCallbackOrigin)
    internal fun attachNative(client:DshAccountAccess){attachAccess(client,"")}
    internal fun hasCurrentNativeAccess():Boolean=rpc?.let{it.identity!=null&&it.current()}==true
    private fun attachAccess(client:DshAccountAccess,loopbackCallbackOrigin:String?){
        if(client.identity!=null&&rpc?.identity==client.identity&&rpc?.current()==true)return
        detach()
        rpc = client
        callbackOrigin = loopbackCallbackOrigin
        _state.value = _state.value.copy(connected = client.identity==null, error = null)

        watchJob = scope.launch {
            try {
                applyView(client,client.getAccountState())
            } catch (e: DshRemoteException) {
                if (rpc!==client||!client.current()||handleRemoteError(e)) return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "Initial account/getState failed: ${e.message}")
            }

            while (rpc===client&&client.current()) {
                try {
                    client.watchAccount().collect { view ->
                        applyView(client,view, autoOpenBrowser = false)
                    }
                    delay(1_000L)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: DshRemoteException) {
                    if (rpc!==client||!client.current()||handleRemoteError(e)) return@launch
                    delay(1_500L)
                } catch (e: Exception) {
                    Log.w(TAG, "account/watch interrupted, retrying: ${e.message}")
                    delay(1_500L)
                }
            }
            if(rpc===client&&!client.current()) _state.value=State(connected=false)
        }
    }

    fun detach() {
        watchJob?.cancel()
        watchJob = null
        signInPollJob?.cancel()
        signInPollJob = null
        rpc = null
        callbackOrigin = null
        openedAttemptId = null
        initializedForSignedIn = false
        _state.value = State(connected = false)
    }

    /**
     * Begins official DeepSeek OAuth sign-in (WeChat / Phone / Password).
     * Automatically opens the authorization URL in the browser once the host provides it.
     */
    suspend fun startSignIn(autoOpenBrowser: Boolean = false): Result<DshAccountView> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 本地引擎尚未连接"))
        val origin = callbackOrigin
            ?: return Result.failure(IllegalStateException("官方账号登录仅支持本机回环引擎 (http://127.0.0.1:<port>)"))

        if(!client.current())return Result.failure(IllegalStateException("DSH account owner changed"))
        if(client.identity==null) _state.value = _state.value.copy(phase=Phase.SIGNING_IN,stage=SignInStage.PREPARING,error=null)
        return try {
            val view = client.startSignIn(callbackOrigin = origin, loginSource = "web")
            applyView(client,view, autoOpenBrowser = autoOpenBrowser)
            if (client.identity==null&&!view.signedIn && view.attempt?.phase?.isActive == true) {
                startActiveSignInFallbackPoll(client, autoOpenBrowser)
            }
            Result.success(view)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            val msg = (e as? DshRemoteException)?.remoteMessage ?: e.message ?: "启动 DeepSeek 官方登录失败"
            if(rpc===client&&client.current())_state.value = _state.value.copy(
                phase = if(client.identity==null) Phase.SIGNED_OUT else _state.value.phase,stage = if(client.identity==null) null else _state.value.stage,error = msg
            )
            Result.failure(e)
        }
    }

    suspend fun cancelSignIn(): Result<Unit> {
        val client = rpc ?: return Result.success(Unit)
        val id = _state.value.attemptId ?: return Result.success(Unit)
        return safeCall {
            val view = client.cancelSignIn(id)
            applyView(client,view, autoOpenBrowser = false)
        }
    }

    suspend fun signOut(): Result<Unit> = withRpc { client ->
        val view = client.signOut()
        check(rpc===client&&client.current()){ "DSH account owner changed" }
        initializedForSignedIn = false
        applyView(client,view, autoOpenBrowser = false)
        ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(context))
        Unit
    }

    /**
     * Explicitly pulls the latest account state from `account/getState` (crucial after
     * returning from the system browser / WeChat when Android may have paused `account/watch`),
     * then refreshes profile & balance if signed in.
     */
    suspend fun refreshState(forceProfileRefresh: Boolean = true) {
        val client = rpc ?: return
        val view = try {
            client.getAccountState()
        } catch (e: DshRemoteException) {
            if(rpc===client&&client.current())handleRemoteError(e)
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "account/getState refresh failed: ${e.message}")
            return
        }
        applyView(client,view, autoOpenBrowser = false)
        if (view.signedIn && forceProfileRefresh) {
            refreshProfileAndBalance()
        }
    }

    suspend fun refreshProfileAndBalance() {
        val client = rpc ?: return
        if (!_state.value.signedIn) return
        val (profile, balance) = coroutineScope {
            val profileDeferred = async { runCatching { client.getAccountProfile() }.getOrNull() }
            val balanceDeferred = async { runCatching { client.getAccountBalance() }.getOrNull() }
            profileDeferred.await() to balanceDeferred.await()
        }
        if(rpc!==client||!client.current())return
        val mergedProfile = profile ?: _state.value.profile
        val mergedBalance = balance ?: _state.value.balance
        _state.value = _state.value.copy(
            profile = mergedProfile,
            balance = mergedBalance
        )
    }

    suspend fun refreshBalanceOnly(): DshAccountBalance? {
        val client = rpc ?: return null
        if (!_state.value.signedIn) return null
        val balance = runCatching { client.getAccountBalance() }.getOrNull() ?: return null
        if(rpc!==client||!client.current())return null
        _state.value = _state.value.copy(balance = balance)
        return balance
    }

    /** Optional fallback: configure a manual DeepSeek API key in `$DSH_HOME/.credentials.yaml`. */
    suspend fun setApiKey(apiKey: String, ref: String = "DEEPSEEK_API_KEY"): Result<Unit> = withRpc { client ->
        client.setProviderKey(apiKey, ref)
        ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(context))
        Unit
    }

    suspend fun clearApiKey(ref: String = "DEEPSEEK_API_KEY"): Result<Unit> = withRpc { client ->
        client.clearProviderKey(ref)
        ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(context))
        Unit
    }

    private suspend inline fun <T> withRpc(block: suspend (DshAccountAccess) -> T): Result<T> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 引擎尚未连接"))
        return safeCall {
            check(rpc===client&&client.current()){ "DSH account owner changed" }
            val result=block(client)
            check(rpc===client&&client.current()){ "DSH account owner changed" }
            result
        }
    }

    private suspend inline fun <T> safeCall(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun handleRemoteError(e: DshRemoteException): Boolean {
        val unsupported = e.code.contains("unknown-method", ignoreCase = true) ||
            e.code.contains("not-found", ignoreCase = true)
        _state.value = if (unsupported) {
            State(phase = Phase.UNSUPPORTED, connected = true)
        } else {
            _state.value.copy(error = e.remoteMessage)
        }
        return unsupported
    }

    private fun applyView(client:DshAccountAccess,view: DshAccountView, autoOpenBrowser: Boolean = true) {
        if(rpc!==client||!client.current())return
        val attempt = view.attempt
        val current = _state.value

        if (view.signedIn) {
            signInPollJob?.cancel()
            signInPollJob = null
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
                // Only run full post-login initialization when transitioning from signed-out/signing-in;
                // on initial startup when already signed in, establishConnection() is already hydrating
                // catalog/sessions/extensions so firing onSignedIn() again would double-hammer Node.
                val transitionedFromSignIn = current.phase == Phase.SIGNING_IN || current.phase == Phase.SIGNED_OUT
                scope.launch {
                    if(rpc!==client||!client.current())return@launch
                    if (transitionedFromSignIn) {
                        runCatching { client.initializeDefaultModel() }
                    }
                    refreshProfileAndBalance()
                    if (transitionedFromSignIn && rpc===client && client.current()) {
                        onSignedIn?.invoke()
                        ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(context))
                    }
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
        signInPollJob?.cancel()
        signInPollJob = null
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

    /**
     * Fallback poller throughout an active sign-in attempt:
     * - Polls fast (250ms) while `initializing` so `authorizeUrl` opens without delay.
     * - Continues polling (1500ms) while `waiting-browser` / `exchanging` / `committing`
     *   so an Android background WebSocket pause never strands the UI after OAuth completes.
     */
    private fun startActiveSignInFallbackPoll(client: DshAccountAccess, autoOpenBrowser: Boolean) {
        signInPollJob?.cancel()
        signInPollJob = scope.launch {
            repeat(240) {
                val intervalMs = if (_state.value.authorizeUrl.isNullOrBlank()) 250L else 1_500L
                delay(intervalMs)
                if (rpc !== client||!client.current()) return@launch
                val cur = _state.value
                if (cur.signedIn || !cur.signingIn) return@launch
                val latest = runCatching { client.getAccountState() }.getOrNull() ?: return@repeat
                applyView(client,latest, autoOpenBrowser = autoOpenBrowser)
                if (latest.signedIn || latest.attempt?.phase?.isActive != true) {
                    return@launch
                }
            }
        }
    }

    private fun mapErrorCode(code: DshSignInErrorCode?): String = when (code) {
        DshSignInErrorCode.NO_RESPONSE -> "无法连接 DeepSeek 登录服务，请检查网络"
        DshSignInErrorCode.NETWORK -> "DeepSeek 服务暂时不可用，请稍后重试"
        DshSignInErrorCode.EXPIRED -> "授权已过期，请重新登录"
        DshSignInErrorCode.STORAGE -> "本地凭据保存失败，请重启 DSH 引擎后重试"
        else -> "登录授权未完成，请重试"
    }

    companion object {
        private const val TAG = "DshAccountManager"

        fun openSystemBrowser(context: Context, url: String): Boolean = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed to open system browser for DSH auth URL: ${err.message}", err)
        }.getOrDefault(false)
    }
}
