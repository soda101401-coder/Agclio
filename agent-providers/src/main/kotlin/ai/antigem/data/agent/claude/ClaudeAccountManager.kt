package ai.antigem.data.agent.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Claude Code account: CLI/auth status, plan usage, OAuth sign-in and sign-out (all through the bridge). */
class ClaudeAccountManager(
    private val scope: CoroutineScope,
    private val client: ClaudeBridgeClient
) {
    private val _status = MutableStateFlow<ClaudeCliStatus?>(null)
    /** `claude --version` + `claude auth status --json`; null until the first check. */
    val status: StateFlow<ClaudeCliStatus?> = _status.asStateFlow()

    private val _statusError = MutableStateFlow<String?>(null)
    /** Why the last check failed (bridge unreachable, outdated, `auth status` error); null when it worked. */
    val statusError: StateFlow<String?> = _statusError.asStateFlow()

    /** Set when the last check failed: BRIDGE_OFFLINE, BRIDGE_OUTDATED or ERROR. */
    private val _failure = MutableStateFlow<ClaudeStatus?>(null)
    private val _checking = MutableStateFlow(false)

    private val _usage = MutableStateFlow<ClaudeUsageInfo?>(null)
    val usage: StateFlow<ClaudeUsageInfo?> = _usage.asStateFlow()

    data class SessionAccount(val sessionId: String, val runtimeId: String, val state: ClaudeStatus,
        internal val origin: String, val status: ClaudeCliStatus? = null,
        val usage: ClaudeUsageInfo? = null, val error: String? = null)
    private val _sessionAccount = MutableStateFlow<SessionAccount?>(null)
    val sessionAccount = _sessionAccount.asStateFlow()
    private var sessionAccountJob: Job? = null

    fun observedSessionAccount(observation: SessionAccount?, id: String?, runtimeId: String?): SessionAccount? =
        observation?.takeIf { it.sessionId == id && it.runtimeId == runtimeId && it.origin == client.settingsScope() }

    fun observedDefaultUsage(observation: ClaudeUsageInfo?): ClaudeUsageInfo? =
        observation?.takeIf { lastSettingsScope == client.settingsScope() }

    fun currentSettingsCliVersion(): String? =
        _status.value?.takeIf { lastSettingsScope == client.settingsScope() }?.version

    fun refreshSessionAccount(sessionId: String, runtimeId: String, force: Boolean = false) {
        val origin = client.settingsScope()
        val previous = observedSessionAccount(_sessionAccount.value, sessionId, runtimeId)
        if (!force && previous != null && sessionAccountJob?.isActive == true) return
        sessionAccountJob?.cancel()
        _sessionAccount.value = previous ?: SessionAccount(sessionId, runtimeId, ClaudeStatus.CHECKING, origin)
        sessionAccountJob = scope.launch {
            val status = client.status(sessionId = sessionId, targetRuntimeId = runtimeId)
            if (!isActive || origin != client.settingsScope()) return@launch
            val cli = status.getOrNull()
            val state = when {
                cli == null -> classify(status.exceptionOrNull() ?: IllegalStateException("Claude status unavailable"))
                else -> nativeState(cli)
            }
            _sessionAccount.value = SessionAccount(sessionId, runtimeId, state, origin, cli,
                previous?.usage?.takeIf { state == ClaudeStatus.READY && previous.status?.auth == cli?.auth },
                status.exceptionOrNull()?.message ?: cli?.auth_error)
            if (state == ClaudeStatus.READY) {
                val usage = client.usage(force, sessionId, runtimeId).getOrNull()
                if (isActive && origin == client.settingsScope() &&
                    observedSessionAccount(_sessionAccount.value, sessionId, runtimeId) != null) {
                    val observed = usage?.takeIf { it.success }?.usage
                    _sessionAccount.value = _sessionAccount.value?.copy(usage = observed)
                    if (force && observed != null) onFreshUsage?.invoke(sessionId, runtimeId, observed)
                }
            }
        }
    }

    fun clearSessionAccount() {
        sessionAccountJob?.cancel()
        _sessionAccount.value = null
    }

    private val _login = MutableStateFlow<ClaudeLoginState?>(null)
    /** In-progress sign-in (null when none). */
    val login: StateFlow<ClaudeLoginState?> = _login.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One-off feedback for toasts. */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** Called after sign-in / sign-out so model info and chats refresh. */
    var onAccountChanged: () -> Unit = {}

    /** One status for the UI: the last check plus any sign-in in progress. */
    val state: StateFlow<ClaudeStatus> = combine(_status, _failure, _login, _checking) { st, failure, login, checking ->
        when {
            login != null -> ClaudeStatus.SIGNING_IN
            // re-checking after a failure (or before the first answer) shows progress; a periodic re-check does not
            checking && (failure != null || st == null) -> ClaudeStatus.CHECKING
            failure != null -> failure
            st == null -> ClaudeStatus.CHECKING
            else -> nativeState(st)
        }
    }.stateIn(scope, SharingStarted.Eagerly, ClaudeStatus.CHECKING)

    private fun nativeState(status: ClaudeCliStatus): ClaudeStatus = when {
        !status.success -> ClaudeStatus.ERROR
        !status.installed -> ClaudeStatus.NOT_INSTALLED
        status.auth?.loggedIn == true -> ClaudeStatus.READY
        status.auth?.loggedIn == false -> ClaudeStatus.SIGNED_OUT
        status.auth_error != null -> ClaudeStatus.ERROR
        else -> ClaudeStatus.CHECKING
    }

    private var pollJob: Job? = null
    private var statusJob: Job? = null

    val isLoggedIn: Boolean get() = _status.value?.auth?.loggedIn == true

    private var lastSettingsScope: String? = null

    fun refreshStatus() {
        val origin = client.settingsScope()
        val runtime = client.settingsRuntimeId()
        if (lastSettingsScope != origin) {
            lastSettingsScope = origin
            _status.value = null
            _failure.value = null
            _statusError.value = null
            _usage.value = null
            _usageUpdatedAt.value = 0L
            usageJob?.cancel()
        }
        statusJob?.cancel()
        _checking.value = true
        statusJob = scope.launch {
            val result = BridgeStartup.readStatus(read = { client.status(targetRuntimeId = runtime) })
            if (!isActive || origin != client.settingsScope()) return@launch
            if (result.isSuccess || result.exceptionOrNull() is ClaudeBridgeOutdatedException) BridgeStartup.markReached()
            result
                .onSuccess {
                    _status.value = it
                    _failure.value = null
                    _statusError.value = it.auth_error?.let { e -> "Could not read the sign-in state: $e" }
                    if (it.auth?.loggedIn == true) refreshUsage(false) else _usage.value = null
                }
                .onFailure {
                    val failure = classify(it)
                    _failure.value = failure
                    _statusError.value = when (failure) {
                        ClaudeStatus.BRIDGE_OUTDATED -> it.message
                        ClaudeStatus.BRIDGE_OFFLINE -> "无法连接桥接服务" + (it.message?.let { m -> "（$m）。" } ?: "。")
                        else -> it.message ?: "状态检查失败"
                    }
                }
            _checking.value = false
        }
    }

    /** The AGY connection saw the bridge go away; Claude goes through the same bridge. */
    fun onBridgeOffline() {
        if (ai.antigem.data.local.RustClaudeRuntime.managesLocal()) return
        statusJob?.cancel()
        _checking.value = false
        _failure.value = ClaudeStatus.BRIDGE_OFFLINE
        _statusError.value = "桥接服务未运行。"
    }

    private fun classify(error: Throwable): ClaudeStatus = when {
        error is ClaudeBridgeOutdatedException -> ClaudeStatus.BRIDGE_OUTDATED
        error.isBridgeUnreachable() -> ClaudeStatus.BRIDGE_OFFLINE
        else -> ClaudeStatus.ERROR
    }

    private val _isRefreshingUsage = MutableStateFlow(false)
    val isRefreshingUsage: StateFlow<Boolean> = _isRefreshingUsage.asStateFlow()

    private val _usageError = MutableStateFlow<String?>(null)
    /** Why the last plan-usage refresh failed (null after a success). */
    val usageError: StateFlow<String?> = _usageError.asStateFlow()

    private val _usageUpdatedAt = MutableStateFlow(0L)
    /** When plan usage was last loaded (ms). */
    val usageUpdatedAt: StateFlow<Long> = _usageUpdatedAt.asStateFlow()

    /** Called after a forced (not cached) usage fetch succeeded: its numbers are the newest there are. */
    var onFreshUsage: ((sessionId: String?, runtimeId: String?, usage: ClaudeUsageInfo) -> Unit)? = null

    private var usageJob: Job? = null
    private var usageJobForced = false
    private var usageGen = 0

    /**
     * [recheckSignIn]: check the sign-in again once the usage is in. `claude auth status` keeps saying "logged in" with an
     * expired login; asking for usage makes the CLI try to renew it, and when that fails it forgets the login, so the
     * check after it sees the sign-out (the app then shows the sign-in instead of failing the next message).
     */
    fun refreshUsage(force: Boolean = true, recheckSignIn: Boolean = false) {
        val origin = client.settingsScope()
        val runtime = client.settingsRuntimeId()
        if (origin != lastSettingsScope) { refreshStatus(); return }
        if (usageJob?.isActive == true) {
            // a manual refresh must not be swallowed by a cached check already on its way (e.g. the sheet opening)
            if (!force || usageJobForced) return
            usageJob?.cancel()
        }
        _isRefreshingUsage.value = true
        usageJobForced = force
        val gen = ++usageGen
        usageJob = scope.launch {
            try {
                client.usage(force, targetRuntimeId = runtime)
                    .onSuccess { resp ->
                        if (!isActive || origin != client.settingsScope()) return@onSuccess
                        if (resp.success) {
                            _usage.value = resp.usage
                            _usageError.value = null
                            _usageUpdatedAt.value = System.currentTimeMillis()
                            if (force) resp.usage?.let { onFreshUsage?.invoke(null, runtime, it) }
                        } else _usageError.value = resp.error ?: "Claude Code 没有返回用量信息"
                    }
                    .onFailure { if (origin == client.settingsScope() && it !is kotlinx.coroutines.CancellationException) _usageError.value = it.message ?: "无法连接桥接服务" }
            } finally {
                // a newer refresh that replaced this one owns the spinner
                if (gen == usageGen && origin == client.settingsScope()) {
                    _isRefreshingUsage.value = false
                    if (recheckSignIn) refreshStatus()
                }
            }
        }
    }

    /** method: "claudeai" (Pro/Max subscription) or "console" (API billing). */
    fun startLogin(method: String) {
        if (_isBusy.value) return
        _isBusy.value = true
        val runtime = client.settingsRuntimeId()
        val origin = client.settingsScope()
        scope.launch {
            if (origin != client.settingsScope()) { _isBusy.value = false; return@launch }
            client.startLogin(method, runtime)
                .onSuccess { resp ->
                    val st = resp.login
                    if (origin != client.settingsScope()) {
                        if (st != null) scope.launch { client.cancelLogin(st.login_id) }
                        _isBusy.value = false
                        return@onSuccess
                    }
                    if (resp.success && st != null) {
                        _login.value = st
                        pollLogin(st.login_id, origin)
                    } else {
                        _messages.tryEmit("登录无法启动：${resp.error ?: "unknown error"}")
                        _isBusy.value = false
                    }
                }
                .onFailure {
                    _messages.tryEmit("登录无法启动：${it.message}")
                    _isBusy.value = false
                }
        }
    }

    /** The code shown on platform.claude.com after a manual sign-in (`code#state`). */
    fun submitCode(code: String) {
        val id = _login.value?.login_id ?: return
        scope.launch {
            client.submitLoginCode(id, code)
                .onSuccess { if (!it.success) _messages.tryEmit("验证码被拒绝：${it.error}") }
                .onFailure { _messages.tryEmit("无法发送验证码：${it.message}") }
        }
    }

    fun cancelLogin() {
        val id = _login.value?.login_id
        pollJob?.cancel()
        _login.value = null
        _isBusy.value = false
        if (id != null) scope.launch { client.cancelLogin(id) }
    }

    fun logout() {
        val origin = client.settingsScope()
        val runtime = client.settingsRuntimeId()
        scope.launch {
            if (origin != client.settingsScope()) return@launch
            _isBusy.value = true
            client.logout(runtime)
                .onSuccess {
                    if (it.success) _messages.tryEmit("已退出 Claude 登录") else _messages.tryEmit("退出登录失败：${it.error}")
                }
                .onFailure { _messages.tryEmit("退出登录失败：${it.message}") }
            _isBusy.value = false
            if (origin == client.settingsScope()) _usage.value = null
            refreshStatus()
            onAccountChanged()
        }
    }

    private fun pollLogin(id: String, origin: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
            while (isActive && _login.value?.login_id == id) {
                delay(1500)
                if (origin != client.settingsScope() || android.os.SystemClock.elapsedRealtime() >= deadline) {
                    _login.value = null
                    _isBusy.value = false
                    client.cancelLogin(id)
                    return@launch
                }
                val st = client.loginState(id).getOrNull()?.login ?: continue
                if (_login.value?.login_id != id || origin != client.settingsScope()) continue
                _login.value = st
                when (st.state) {
                    "success" -> {
                        _messages.tryEmit("已登录 Claude")
                        finishLogin()
                        return@launch
                    }
                    "error", "cancelled" -> {
                        _messages.tryEmit("Sign-in failed: ${st.error ?: st.state}")
                        _login.value = null
                        _isBusy.value = false
                        return@launch
                    }
                }
            }
        }
    }

    private fun finishLogin() {
        _login.value = null
        _isBusy.value = false
        refreshStatus()
        onAccountChanged()
    }
}
