package com.agclio.data.agent.claude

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
    private var accountChanging = false
    private var loginStartJob: Job? = null

    private val _usage = MutableStateFlow<ClaudeUsageInfo?>(null)
    val usage: StateFlow<ClaudeUsageInfo?> = _usage.asStateFlow()
    val quotaScope = client.observeQuotaScope()
        .stateIn(scope, SharingStarted.Eagerly, client.settingsScope() to client.quotaHostGeneration())
    private var usageOwner: Pair<String, String?>? = null

    data class SessionAccount(val sessionId: String, val runtimeId: String?, val state: ClaudeStatus,
        internal val origin: String, internal val hostGeneration: String?, internal val owner: Any,
        val status: ClaudeCliStatus? = null, val usage: ClaudeUsageInfo? = null, val error: String? = null)
    private val _sessionAccount = MutableStateFlow<SessionAccount?>(null)
    val sessionAccount = _sessionAccount.asStateFlow()
    private var sessionAccountJob: Job? = null

    fun observedSessionAccount(observation: SessionAccount?, id: String?, runtimeId: String?, owner: Any?): SessionAccount? =
        observation?.takeIf { it.sessionId == id && it.runtimeId == runtimeId && it.owner == owner &&
            it.origin == client.settingsScope() && it.hostGeneration == client.quotaHostGeneration() }

    fun observedDefaultUsage(observation: ClaudeUsageInfo?): ClaudeUsageInfo? =
        observation?.takeIf { usageOwner == (client.settingsScope() to client.quotaHostGeneration()) }

    fun currentSettingsCliVersion(): String? =
        _status.value?.takeIf { lastSettingsScope == client.settingsScope() }?.version

    fun refreshSessionAccount(sessionId: String, runtimeId: String?, force: Boolean, currentOwner: () -> Any?) {
        val owner = currentOwner() ?: return clearSessionAccount()
        val origin = client.settingsScope()
        val generation = client.quotaHostGeneration()
        val previous = observedSessionAccount(_sessionAccount.value, sessionId, runtimeId, owner)
        if (!force && previous != null && sessionAccountJob?.isActive == true) return
        if (accountChanging) return clearSessionAccount()
        sessionAccountJob?.cancel()
        _sessionAccount.value = SessionAccount(sessionId, runtimeId, ClaudeStatus.CHECKING, origin, generation, owner)
        sessionAccountJob = scope.launch {
            fun current() = isActive && !accountChanging && origin == client.settingsScope() &&
                generation == client.quotaHostGeneration() && owner == currentOwner()
            val status = client.status(sessionId = sessionId, targetRuntimeId = runtimeId)
            if (!current()) return@launch
            val cli = status.getOrNull()
            val state = if (cli == null) classify(status.exceptionOrNull() ?: IllegalStateException("Claude status unavailable"))
                else nativeState(cli)
            _sessionAccount.value = SessionAccount(sessionId, runtimeId, state, origin, generation, owner,
                status = cli, error = status.exceptionOrNull()?.message ?: cli?.auth_error)
            if (state != ClaudeStatus.READY) return@launch
            val receipt = client.usage(force, sessionId, runtimeId).getOrNull()
            if (current()) _sessionAccount.value = _sessionAccount.value?.copy(
                usage = confirmedQuotaUsage(cli?.auth, receipt)?.copy(observedAtMs = System.currentTimeMillis()),
            )
        }
    }

    fun clearSessionAccount() {
        sessionAccountJob?.cancel()
        _sessionAccount.value = null
    }

    private fun invalidateDefaultUsage() {
        ++usageGen
        usageJob?.cancel()
        _usage.value = null
        usageOwner = null
        _usageUpdatedAt.value = 0L
        _usageError.value = null
        _isRefreshingUsage.value = false
    }

    private fun invalidateAccountQuota() {
        invalidateDefaultUsage()
        clearSessionAccount()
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
            invalidateAccountQuota()
        }
        statusJob?.cancel()
        invalidateDefaultUsage()
        _checking.value = true
        statusJob = scope.launch {
            val result = BridgeStartup.readStatus(read = { client.status(targetRuntimeId = runtime) })
            if (!isActive || origin != client.settingsScope()) return@launch
            if (result.isSuccess || result.exceptionOrNull() is ClaudeBridgeOutdatedException) BridgeStartup.markReached()
            result
                .onSuccess {
                    if (_status.value?.auth != it.auth || nativeState(it) != ClaudeStatus.READY) invalidateAccountQuota()
                    _status.value = it
                    _failure.value = null
                    _statusError.value = it.auth_error?.let { e -> "Could not read the sign-in state: $e" }
                    if (nativeState(it) == ClaudeStatus.READY && !accountChanging) refreshUsage(false)
                }
                .onFailure {
                    invalidateAccountQuota()
                    _status.value = null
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
        if (com.agclio.data.local.RustClaudeRuntime.managesLocal()) return
        statusJob?.cancel()
        invalidateAccountQuota()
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
        if (accountChanging) return
        if (origin != lastSettingsScope || _status.value == null) { refreshStatus(); return }
        val auth = _status.value?.takeIf { nativeState(it) == ClaudeStatus.READY }?.auth ?: return
        val generation = client.quotaHostGeneration()
        if (usageJob?.isActive == true) {
            // a manual refresh must not be swallowed by a cached check already on its way (e.g. the sheet opening)
            if (!force || usageJobForced) return
            usageJob?.cancel()
        }
        invalidateDefaultUsage()
        _isRefreshingUsage.value = true
        usageJobForced = force
        val gen = ++usageGen
        usageJob = scope.launch {
            try {
                client.usage(force, targetRuntimeId = runtime)
                    .onSuccess { resp ->
                        if (!isActive || gen != usageGen || accountChanging ||
                            origin != client.settingsScope() || auth != _status.value?.auth ||
                            (generation != null && generation != client.quotaHostGeneration())) return@onSuccess
                        val observed = confirmedQuotaUsage(auth, resp)
                        if (observed != null) {
                            usageOwner = origin to client.quotaHostGeneration()
                            val timestamp = System.currentTimeMillis()
                            _usage.value = observed.copy(observedAtMs = timestamp)
                            _usageUpdatedAt.value = timestamp
                        } else {
                            _usageError.value = resp.error ?: "Claude Code 没有返回已确认的用量信息"
                        }
                    }
                    .onFailure {
                        if (gen == usageGen && origin == client.settingsScope() && it !is kotlinx.coroutines.CancellationException)
                            _usageError.value = it.message ?: "无法连接桥接服务"
                    }
            } finally {
                // a newer refresh that replaced this one owns the spinner
                if (gen == usageGen && origin == client.settingsScope()) {
                    _isRefreshingUsage.value = false
                    if (recheckSignIn && _usage.value == null) refreshStatus()
                }
            }
        }
    }

    /** method: "claudeai" (Pro/Max subscription) or "console" (API billing). */
    fun startLogin(method: String) {
        if (_isBusy.value) return
        _isBusy.value = true
        statusJob?.cancel()
        accountChanging = true
        invalidateAccountQuota()
        val runtime = client.settingsRuntimeId()
        val origin = client.settingsScope()
        loginStartJob?.cancel()
        loginStartJob = scope.launch {
            var handedOffToPoll = false
            try {
                if (origin != client.settingsScope()) return@launch
                client.startLogin(method, runtime)
                    .onSuccess { resp ->
                        val st = resp.login
                        if (origin != client.settingsScope()) {
                            if (st != null) scope.launch { client.cancelLogin(st.login_id) }
                            return@onSuccess
                        }
                        if (resp.success && st != null) {
                            _login.value = st
                            handedOffToPoll = true
                            pollLogin(st.login_id, origin)
                        } else {
                            _messages.tryEmit("登录无法启动：${resp.error ?: "unknown error"}")
                        }
                    }
                    .onFailure {
                        _messages.tryEmit("登录无法启动：${it.message}")
                    }
            } finally {
                if (!handedOffToPoll) {
                    accountChanging = false
                    _isBusy.value = false
                }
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
        loginStartJob?.cancel()
        loginStartJob = null
        pollJob?.cancel()
        _login.value = null
        _isBusy.value = false
        if (id != null) {
            scope.launch {
                try {
                    client.cancelLogin(id)
                } finally {
                    accountChanging = false
                    refreshStatus()
                    onAccountChanged()
                }
            }
        } else {
            accountChanging = false
            refreshStatus()
        }
    }

    fun logout() {
        val origin = client.settingsScope()
        val runtime = client.settingsRuntimeId()
        scope.launch {
            if (origin != client.settingsScope()) return@launch
            _isBusy.value = true
            statusJob?.cancel()
            accountChanging = true
            invalidateAccountQuota()
            try {
                client.logout(runtime)
                    .onSuccess {
                        if (it.success) _messages.tryEmit("已退出 Claude 登录") else _messages.tryEmit("退出登录失败：${it.error}")
                    }
                    .onFailure { _messages.tryEmit("退出登录失败：${it.message}") }
            } finally {
                accountChanging = false
                _isBusy.value = false
            }
            refreshStatus()
            onAccountChanged()
        }
    }

    private fun pollLogin(id: String, origin: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
            var consecutiveFailures = 0
            while (isActive && _login.value?.login_id == id) {
                delay(1500)
                if (origin != client.settingsScope() || android.os.SystemClock.elapsedRealtime() >= deadline) {
                    _login.value = null
                    _isBusy.value = false
                    client.cancelLogin(id)
                    accountChanging = false
                    refreshStatus()
                    return@launch
                }
                val stateResult = client.loginState(id)
                val st = stateResult.getOrNull()?.login
                if (st == null) {
                    consecutiveFailures++
                    if (consecutiveFailures >= 5) {
                        _messages.tryEmit("登录状态查询失败：${stateResult.exceptionOrNull()?.message ?: "无法连接到本地服务"}")
                        _login.value = null
                        accountChanging = false
                        _isBusy.value = false
                        refreshStatus()
                        return@launch
                    }
                    continue
                }
                consecutiveFailures = 0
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
                        accountChanging = false
                        _isBusy.value = false
                        refreshStatus()
                        return@launch
                    }
                }
            }
        }
    }

    private fun finishLogin() {
        accountChanging = false
        _login.value = null
        _isBusy.value = false
        refreshStatus()
        onAccountChanged()
    }
}

/** Accept only a Rust/native receipt from the authenticated account that owns the presentation. */
internal fun confirmedQuotaUsage(auth: ClaudeAuthStatus?, response: ClaudeUsageResponse?): ClaudeUsageInfo? {
    if (auth?.loggedIn != true || response?.success != true) return null
    val usage = response.usage ?: return null
    val groups = usage.quotaGroups ?: return null // An old bridge is not an authoritative quota source.
    if (groups.isEmpty()) return usage
    val account = auth.email?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val organization = auth.orgName?.trim()?.takeIf(String::isNotEmpty)
    return usage.takeIf {
        account.equals(response.quotaAccount?.trim(), ignoreCase = true) &&
            (organization == null || organization == response.quotaOrganization?.trim())
    }
}
