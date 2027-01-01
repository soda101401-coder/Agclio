package com.agclio.data.agent.dsh

import com.agclio.protocol.dsh.DshAccountBalance
import com.agclio.protocol.dsh.DshAccountLinks
import com.agclio.protocol.dsh.DshAccountProfile
import com.agclio.protocol.dsh.DshAccountView
import com.agclio.protocol.dsh.DshRemoteException
import com.agclio.protocol.dsh.DshSignInErrorCode
import com.agclio.protocol.dsh.DshSignInPhase
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Projects one authenticated Rust DSH account owner. Android UI handles the browser. */
class DshAccountManager(
    private val scope: CoroutineScope,
    private val onSignedIn: (() -> Unit)? = null,
    private val onAuthChanged: suspend () -> Unit = {},
) {
    @ConsistentCopyVisibility
    data class BrowserRequest internal constructor(
        internal val owner: String,
        internal val attemptId: String,
        internal val url: String,
    )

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
        val browserRequest: BrowserRequest? = null,
        val profile: DshAccountProfile? = null,
        val balance: DshAccountBalance? = null,
        val links: DshAccountLinks? = null,
        val error: String? = null,
        val connected: Boolean = false,
        val balanceObservedAtMs: Long = 0L,
    ) {
        val signedIn: Boolean get() = phase == Phase.SIGNED_IN
        val signingIn: Boolean get() = phase == Phase.SIGNING_IN
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var rpc: DshAccountAccess? = null

    private val accountGate = Any()
    private var viewRevision = 0L
    // A native sign-in lifecycle, distinct from transport identity and repeated same-state views.
    private var signedInGeneration = 0L
    private var explicitAttempt: String? = null
    private var openedAttempt: String? = null
    private var watchJob: Job? = null
    private var initializedForSignedIn = false

    internal fun hasCurrentNativeAccess(): Boolean = rpc?.current() == true

    internal fun attachNative(client: DshAccountAccess) = synchronized(accountGate) {
        if (rpc?.identity == client.identity && rpc?.current() == true) return@synchronized
        detach()
        rpc = client
        applyView(client, client.snapshot)

        watchJob = scope.launch {
            while (rpc===client&&client.current()) {
                try {
                    client.watchAccount().collect { view ->
                        applyView(client, view)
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
            synchronized(accountGate) {
                if (rpc === client && !client.current()) _state.value = State(connected = false)
            }
        }
    }

    fun detach() = synchronized(accountGate) {
        watchJob?.cancel()
        watchJob = null
        rpc = null
        explicitAttempt = null
        openedAttempt = null
        viewRevision = 0L
        ++signedInGeneration
        initializedForSignedIn = false
        _state.value = State(connected = false)
    }

    /** Only a user-started transaction may ask the foreground UI to open a link. */
    suspend fun startSignIn(): Result<DshAccountView> = withRpc { client ->
        val before = synchronized(accountGate) { viewRevision }
        val view = try {
            client.startSignIn()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            synchronized(accountGate) {
                if (rpc === client && client.current()) {
                    _state.value = _state.value.copy(error =
                        (failure as? DshRemoteException)?.remoteMessage ?: failure.message)
                }
            }
            throw failure
        }
        synchronized(accountGate) {
            check(rpc === client && client.current()) { "DSH account owner changed" }
            explicitAttempt = view.attempt?.takeIf { !view.signedIn && it.phase.isActive }?.id
            // A watch observation received while the write was in flight is newer to
            // this projection; do not replace it with the write response.
            if (viewRevision == before) applyView(client, view)
            else _state.value = withBrowserRequest(client, _state.value)
        }
        view
    }

    /** Settings and chat share this one foreground browser authorization. */
    fun takeBrowserUrl(request: BrowserRequest): String? = synchronized(accountGate) {
        val client = rpc ?: return@synchronized null
        val current = _state.value
        if (!client.current() || client.identity != request.owner || current.browserRequest != request ||
            current.attemptId != explicitAttempt || openedAttempt == request.attemptId) return@synchronized null
        openedAttempt = request.attemptId
        _state.value = current.copy(browserRequest = null)
        request.url
    }

    private fun withBrowserRequest(client: DshAccountAccess, state: State): State {
        val id = state.attemptId
        val url = state.authorizeUrl
        val matches = state.stage == SignInStage.WAITING_BROWSER && id != null &&
            id == explicitAttempt && id != openedAttempt && !url.isNullOrBlank()
        return state.copy(browserRequest = if (matches) BrowserRequest(client.identity, checkNotNull(id), checkNotNull(url)) else null)
    }

    suspend fun cancelSignIn(): Result<Unit> {
        val client = rpc ?: return Result.success(Unit)
        val id = _state.value.attemptId ?: return Result.success(Unit)
        return safeCall {
            val view = client.cancelSignIn(id)
            applyView(client, view)
        }
    }

    suspend fun signOut(): Result<Unit> = withRpc { client ->
        val view = client.signOut()
        check(rpc===client&&client.current()){ "DSH account owner changed" }
        applyView(client, view)
        onAuthChanged()
    }

    /**
     * Explicitly pulls the latest account state from `account/getState` (crucial after
     * returning from the system browser / WeChat when Android may have paused `account/watch`),
     * then refreshes profile & balance if signed in.
     */
    suspend fun refreshState(forceProfileRefresh: Boolean = true) {
        val (client, revision) = synchronized(accountGate) { (rpc ?: return) to viewRevision }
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
        val observed = synchronized(accountGate) {
            if (rpc !== client || !client.current() || viewRevision != revision) return
            applyView(client, view)
            signedInGeneration.takeIf { _state.value.signedIn }
        }
        if (observed != null && forceProfileRefresh) refreshProfileAndBalance(client, observed)
    }

    private fun currentSignedIn(client: DshAccountAccess, generation: Long): Boolean =
        rpc === client && client.current() && _state.value.signedIn && signedInGeneration == generation

    suspend fun refreshProfileAndBalance() {
        val (client, generation) = synchronized(accountGate) {
            val native = rpc ?: return
            if (!currentSignedIn(native, signedInGeneration)) return
            native to signedInGeneration
        }
        refreshProfileAndBalance(client, generation)
    }

    private suspend fun refreshProfileAndBalance(client: DshAccountAccess, generation: Long) {
        val (profile, balance) = coroutineScope {
            val profileDeferred = async { runCatching { client.getAccountProfile() }.getOrNull() }
            val balanceDeferred = async { runCatching { client.getAccountBalance() }.getOrNull() }
            profileDeferred.await() to balanceDeferred.await()
        }
        synchronized(accountGate) {
            if (!currentSignedIn(client, generation)) return
            _state.value = _state.value.copy(
                profile = profile ?: _state.value.profile,
                balance = balance ?: _state.value.balance,
                balanceObservedAtMs = if (balance != null) System.currentTimeMillis() else _state.value.balanceObservedAtMs,
            )
        }
    }

    suspend fun refreshBalanceOnly(): DshAccountBalance? {
        val (client, generation) = synchronized(accountGate) {
            val native = rpc ?: return null
            if (!currentSignedIn(native, signedInGeneration)) return null
            native to signedInGeneration
        }
        val balance = runCatching { client.getAccountBalance() }.getOrNull() ?: return null
        return synchronized(accountGate) {
            if (!currentSignedIn(client, generation)) return@synchronized null
            _state.value = _state.value.copy(balance = balance, balanceObservedAtMs = System.currentTimeMillis())
            balance
        }
    }

    /** Optional fallback: configure a manual DeepSeek API key in `$DSH_HOME/.credentials.yaml`. */
    suspend fun setApiKey(apiKey: String, ref: String = "DEEPSEEK_API_KEY"): Result<Unit> = withRpc { client ->
        client.setProviderKey(apiKey, ref)
        onAuthChanged()
    }

    suspend fun clearApiKey(ref: String = "DEEPSEEK_API_KEY"): Result<Unit> = withRpc { client ->
        client.clearProviderKey(ref)
        onAuthChanged()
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

    private fun applyView(client: DshAccountAccess, view: DshAccountView) = synchronized(accountGate) {
        if (rpc !== client || !client.current()) return@synchronized
        ++viewRevision
        val attempt = view.attempt
        val current = _state.value

        if (current.signedIn != view.signedIn) {
            ++signedInGeneration
            initializedForSignedIn = false
        }
        if (view.signedIn) {
            explicitAttempt = null
            _state.value = current.copy(
                browserRequest = null,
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
                val generation = signedInGeneration
                scope.launch {
                    if (!synchronized(accountGate) { currentSignedIn(client, generation) }) return@launch
                    if (transitionedFromSignIn) {
                        runCatching { client.initializeDefaultModel() }
                    }
                    if (!synchronized(accountGate) { currentSignedIn(client, generation) }) return@launch
                    refreshProfileAndBalance(client, generation)
                    if (transitionedFromSignIn && synchronized(accountGate) { currentSignedIn(client, generation) }) {
                        onSignedIn?.invoke()
                        onAuthChanged()
                    }
                }
            }
            return@synchronized
        }

        if (attempt != null && attempt.phase.isActive) {
            val stage = when (attempt.phase) {
                DshSignInPhase.INITIALIZING -> SignInStage.PREPARING
                DshSignInPhase.WAITING_BROWSER -> SignInStage.WAITING_BROWSER
                DshSignInPhase.EXCHANGING, DshSignInPhase.COMMITTING -> SignInStage.FINISHING
                else -> null
            }
            _state.value = withBrowserRequest(client, current.copy(
                phase = Phase.SIGNING_IN,
                stage = stage,
                attemptId = attempt.id,
                authorizeUrl = attempt.authorizeUrl,
                profile = null,
                balance = null,
                balanceObservedAtMs = 0L,
                links = view.links ?: current.links,
                error = null,
                connected = true,
            ))
            return@synchronized
        }

        val failureText = when (attempt?.phase) {
            DshSignInPhase.EXPIRED -> "登录授权已超时，请重试"
            DshSignInPhase.FAILED -> mapErrorCode(attempt.errorCode)
            else -> null
        }
        explicitAttempt = null
        initializedForSignedIn = false
        _state.value = current.copy(
            phase = Phase.SIGNED_OUT,
            stage = null,
            attemptId = null,
            authorizeUrl = null,
            browserRequest = null,
            profile = null,
            balance = null,
            balanceObservedAtMs = 0L,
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

    companion object {
        private const val TAG = "DshAccountManager"
    }
}
