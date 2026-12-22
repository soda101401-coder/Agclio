package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.ModelCatalogBridgeClient
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import android.util.Log
import java.util.UUID
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.domain.model.agyReasoningVariants
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.domain.model.PendingToolApproval
import kotlinx.coroutines.CoroutineScope

internal fun AgyChatBackend.cacheOriginKey(origin: QueueOrigin? = null): String {
    val runtimeId = origin?.runtimeId
    if (!runtimeId.isNullOrBlank()) return "local:$runtimeId"
    if (origin != null) return "remote:${origin.hub}"
    return if (AuthPreferences.isRemoteEndpoint()) {
        "remote:" + AuthPreferences.currentHubUrl
    } else {
        val id = runCatching {
            ai.antigem.data.local.RuntimeEnvironments.current(application).id
        }.getOrDefault("default")
        "local:$id"
    }
}

internal fun AgyChatBackend.restoreBootCache() {
    val origin = queueOrigin()
    val key = cacheOriginKey()
    if (_availableModels.value.isEmpty()) {
        bootCache.loadCatalog(key)?.let { applyBootCatalog(it) }
        if (_availableModels.value.isEmpty()) restoreBridgeCatalogIfEmpty(origin)
    }
    if (_userEmail.value.isNullOrBlank()) {
        bootCache.loadUserEmail(key)?.let { _userEmail.value = it }
    }
}

private fun AgyChatBackend.restoreBridgeCatalogIfEmpty(origin: QueueOrigin) {
    if (origin.runtimeId == null || !ModelCatalogBridgeClient.isAvailable()) return
    val key = cacheOriginKey(origin)
    val scope = ModelCatalogBridgeClient.storageScope()
    val revision = authReadRevision.get()
    backendScope.launch(Dispatchers.Main.immediate) {
        val cached = withContext(Dispatchers.IO) { bootCache.loadCatalogPreferRust(key, scope) } ?: return@launch
        synchronized(this@restoreBridgeCatalogIfEmpty) {
            if (queueOrigin() == origin && authReadRevision.get() == revision &&
                ModelCatalogBridgeClient.storageScope() == scope && _availableModels.value.isEmpty()
            ) {
                applyBootCatalog(cached)
            }
        }
    }
}

private fun AgyChatBackend.applyBootCatalog(cached: AgyBootCache.CachedCatalog) {
    _availableModels.value = cached.models
    ai.antigem.data.remote.AgyHubClient.updateModelRegistry(cached.models)
    if (_selectedModelId.value.isBlank()) {
        _selectedModelId.value = cached.selectedModelId.ifBlank {
            (cached.models.firstOrNull { it.isDefault } ?: cached.models.first()).id
        }
    }
    recomputeEnabledModels()
}

internal fun AgyChatBackend.setModelEnabledImpl(modelId: String, isEnabled: Boolean) {
    val currentIds = _enabledModelIds.value?.toMutableSet() ?: _availableModels.value.map { it.id }.toMutableSet()
    if (isEnabled) {
        currentIds.add(modelId)
    } else {
        if (currentIds.size > 1) { // Don't allow disabling all models
            currentIds.remove(modelId)
        }
    }
    backendScope.launch {
        authPrefs.saveEnabledModelIds(currentIds)
    }
}

internal fun AgyChatBackend.recomputeEnabledModels() {
    val all = _availableModels.value
    val enabledSet = _enabledModelIds.value
    val filtered = if (enabledSet.isNullOrEmpty()) {
        all
    } else {
        all.filter { it.id in enabledSet || it.key in enabledSet }
    }
    _enabledModels.value = if (filtered.isNotEmpty()) filtered else all

    // Only switch if user has an explicit filter AND current selection is not in the filtered enabled list
    val currentSelected = _selectedModelId.value
    if (!enabledSet.isNullOrEmpty() && currentSelected.isNotBlank()) {
        val isCurrentEnabled = _enabledModels.value.any { it.id == currentSelected || it.key == currentSelected }
        if (!isCurrentEnabled) {
            _enabledModels.value.firstOrNull()?.let {
                selectModel(it.id)
            }
        }
    }
}

internal fun AgyChatBackend.checkBridgeHealthImpl() {
    if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
        bridgeHealthJob?.cancel()
        val host = ai.antigem.data.local.LocalServerManager.rustHostConnection()
        _isBridgeOnline.value = host.generation != null && host.status is ai.antigem.data.local.LocalServerStatus.Running
        return
    }
    if (bridgeHealthJob?.isActive == true) return
    bridgeHealthJob = backendScope.launch(Dispatchers.IO) {
        val bridgeUrl = authPrefs.agyBridgeHttpUrl.firstOrNull() ?: AuthPreferences.currentBridgeHttpUrl
        val reachable = agyBridgeService.checkServerHealth(bridgeUrl)
        currentCoroutineContext().ensureActive()
        if (!ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
            bridgeUrl == (authPrefs.agyBridgeHttpUrl.firstOrNull() ?: AuthPreferences.currentBridgeHttpUrl)) {
            _isBridgeOnline.value = reachable
        }
    }
}

// Login can legitimately change the account, but never the owning Hub.
internal fun AgyChatBackend.loginOrigin() = queueOrigin().copy(account = 0, execution = 0)

internal fun AgyChatBackend.onDrawerOpenedImpl() {
    val isLoggedIn = _agyAuthInfo.value.isLoggedIn
    val now = System.currentTimeMillis()
    if (!isLoggedIn) {
        // Not authenticated: check every single time user opens sidebar
        checkAgyAuthStatus(userInitiated = false)
    } else {
        // Authenticated: only check after 2 minutes (120,000ms) have passed
        if (now - lastAuthCheckTimeMs >= 120_000L) {
            checkAgyAuthStatus(userInitiated = false)
        }
    }
}

internal fun AgyChatBackend.cancelAgyLoginImpl() {
    loginRevision.incrementAndGet()
    authReadRevision.incrementAndGet()
    loginRpcJob?.cancel()
    clearLoginPresentation(loginRevision.get())
    checkAgyAuthStatus(userInitiated = false)
}

/** [accountChanged]: the agy login was swapped; quotas and models are reloaded for the new account. */
internal fun AgyChatBackend.checkAgyAuthStatusImpl(userInitiated: Boolean, accountChanged: Boolean) {
    if (_isAuthBusy.value) return
    val local = LocalServerManager.ownsAgyHub()
    val origin = queueOrigin()
    val observed = if (local) LocalServerManager.currentAgyHubRpcBinding(origin.runtimeId) else null
    if (local && (observed == null || (!userInitiated && observed.loggedIn == null))) return
    projectAccount(origin)
    val revision = authReadRevision.incrementAndGet()
    val pinned = runCatching { AgyHubPinnedOperation.capture(origin.runtimeId) }.getOrNull() ?: return
    backendScope.launch(pinned) {
        fun current() = queueOrigin() == origin && authReadRevision.get() == revision
        if (!current()) return@launch
        val emailBefore = _agyAuthInfo.value.email.takeIf { _agyAuthInfo.value.isLoggedIn }
        // "Checking sign-in…" only while the sign-in state is unknown (or the user asked). A background re-check of
        // a confirmed sign-in stays silent: the status only changes if the answer differs (signed out).
        val alreadySignedIn = _agyAuthInfo.value.isLoggedIn && !_agyAuthInfo.value.isOffline
        if (userInitiated || !alreadySignedIn) agyBridgeService.updateAuthChecking(true)
        // Local CLI authentication is readable even when Internet access is unavailable.
        if (!local && !isNetworkConnected()) {
            android.util.Log.d("ChatViewModel", "Skipping auth status check: device is offline.")
            _agyAuthInfo.value = _agyAuthInfo.value.copy(
                status = ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.OFFLINE,
                isOffline = true
            )
            _isAuthBusy.value = false
            agyBridgeService.updateAuthChecking(false)
            if (userInitiated) {
                _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_check_offline))
            }
            return@launch
        }
        val hubUrl = origin.hub
        val nativeAuth = if (local) LocalServerManager.currentAgyHubRpcBinding(origin.runtimeId)?.loggedIn else null
        // The native login result is usable before optional profile and quota reads.
        if (nativeAuth == true && current()) {
            _agyAuthInfo.value = _agyAuthInfo.value.copy(
                status = AgyHubClient.AgyAuthStatus.AUTHENTICATED, isLoggedIn = true, isOffline = false
            )
            agyBridgeService.updateAuthState(isAuth = true, isChecking = false)
        }
        var res = if (!userInitiated && nativeAuth == false) {
            Result.success(AgyHubClient.AgyAuthInfo(status = AgyHubClient.AgyAuthStatus.UNAUTHENTICATED))
        } else agyHubClient.fetchDetailedAuthInfo(
            hubUrl = hubUrl,
            refreshAuth = userInitiated || !local,
            onAuthConfirmed = { loggedIn ->
                if (loggedIn && current()) {
                    _agyAuthInfo.value = _agyAuthInfo.value.copy(
                        status = AgyHubClient.AgyAuthStatus.AUTHENTICATED,
                        isLoggedIn = true,
                        isOffline = false
                    )
                    agyBridgeService.updateAuthState(isAuth = true, isChecking = false)
                }
            }
        )

        // Old remote bridges have no native readiness observation.
        if (res.isFailure && !userInitiated && !local && !RemoteServerManager.usesManagedRustAgy()) {
            delay(800)
            if (!current()) return@launch
            if (isNetworkConnected()) {
                res = agyHubClient.fetchDetailedAuthInfo(hubUrl)
            }
            if (res.isFailure) {
                delay(1500)
                if (!current()) return@launch
                if (isNetworkConnected()) {
                    res = agyHubClient.fetchDetailedAuthInfo(hubUrl)
                }
            }
        }

        if (!current()) return@launch
        if (res.isSuccess) {
            val info = res.getOrThrow()
            _agyAuthInfo.value = info
            agyBridgeService.updateAuthState(isAuth = info.isLoggedIn, isChecking = false)
            if (info.isLoggedIn) {
                lastAuthCheckTimeMs = System.currentTimeMillis()
                _isAuthBusy.value = false
                _pendingLoginUrl.value = null
                if (userInitiated) {
                    _authFeedbackMessage.tryEmit(
                        application.getString(R.string.agy_auth_signed_in_as, info.displayName.ifBlank { info.email })
                    )
                } else if (accountChanged && info.email.isNotBlank() && !info.email.equals(emailBefore, ignoreCase = true)) {
                    _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_account_switched, info.email))
                }
                refreshQuotas(force = accountChanged)
            } else {
                resetQuotaState()
                bootCache.clearOrigin(cacheOriginKey(origin))
                _availableModels.value = emptyList()
                recomputeEnabledModels()
                if (userInitiated) _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_not_signed_in))
            }
        } else {
            val observed = if (local) LocalServerManager.currentAgyHubRpcBinding(origin.runtimeId)?.loggedIn else null
            // A profile read failure does not invalidate the native CLI's login result.
            if (observed != null) {
                _agyAuthInfo.value = if (observed) _agyAuthInfo.value.copy(
                    status = AgyHubClient.AgyAuthStatus.AUTHENTICATED, isLoggedIn = true, isOffline = false
                ) else AgyHubClient.AgyAuthInfo(status = AgyHubClient.AgyAuthStatus.UNAUTHENTICATED)
                agyBridgeService.updateAuthState(isAuth = observed, isChecking = false)
            } else {
                _agyAuthInfo.value = _agyAuthInfo.value.copy(
                    status = AgyHubClient.AgyAuthStatus.OFFLINE, isOffline = true
                )
                agyBridgeService.updateAuthChecking(false)
            }
            if (userInitiated) {
                _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_server_unreachable))
            }
        }
    }
}

/** Native Login/GetAuthStatus owns the authentication result. Details and quota
 * are refreshed afterwards and cannot turn a successful login into a failure. */
internal fun AgyChatBackend.finishHubLogin(hubUrl: String, current: () -> Boolean) {
    if (!current() || !_isAuthBusy.value) return
    _agyAuthInfo.value = ai.antigem.data.remote.AgyHubClient.AgyAuthInfo(
        status = ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.AUTHENTICATED,
        isLoggedIn = true
    )
    agyBridgeService.updateAuthState(isAuth = true, isChecking = false)
    lastAuthCheckTimeMs = System.currentTimeMillis()
    _isAuthBusy.value = false
    _pendingLoginUrl.value = null
    _agyLoginIssue.value = null
    agyBridgeService.clearNativeLoginFeedback()
    _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_login_success))
    val pinned = runCatching { AgyHubPinnedOperation.capture(loginOrigin().runtimeId) }.getOrNull() ?: return
    backendScope.launch(pinned) {
        val info = agyHubClient.fetchDetailedAuthInfo(hubUrl).getOrNull()
        if (!current()) return@launch
        if (info?.isLoggedIn == true) _agyAuthInfo.value = info
        refreshQuotas(force = true)
    }
}

/** The installed legacy bridge has no managed native auth observation. */
internal suspend fun AgyChatBackend.awaitLegacyLogin(hubUrl: String, current: () -> Boolean): Boolean =
    kotlinx.coroutines.withTimeoutOrNull(420_000L) {
        while (current()) {
            delay(3_000)
            if (!current()) break
            if (agyHubClient.getAuthStatus(hubUrl).getOrNull() == true) return@withTimeoutOrNull true
        }
        false
    } == true

/** An active login already observes its originating endpoint. */
internal fun AgyChatBackend.onLoginCallbackForwardedImpl() {
    if (_isAuthBusy.value) return
    if (LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) checkAgyAuthStatus()
    else observeExternalLegacyLogin()
}

internal fun AgyChatBackend.observeExternalLegacyLogin() {
    if (_isAuthBusy.value || loginRpcJob?.isCompleted == false) return
    val revision = loginRevision.incrementAndGet()
    val origin = loginOrigin()
    fun current() = loginRevision.get() == revision && loginOrigin() == origin
    authReadRevision.incrementAndGet()
    _isAuthBusy.value = true
    agyBridgeService.updateAuthChecking(true)
    loginRpcJob = backendScope.launch {
        try {
            if (awaitLegacyLogin(origin.hub, ::current) && current()) finishHubLogin(origin.hub, ::current)
        } finally {
            clearLoginPresentation(revision)
        }
    }
}

internal fun AgyChatBackend.clearLoginPresentation(revision: Long) {
    if (loginRevision.get() != revision) return
    _isAuthBusy.value = false
    _pendingLoginUrl.value = null
    agyBridgeService.clearNativeLoginFeedback()
    agyBridgeService.updateAuthChecking(false)
}

internal fun AgyChatBackend.loginToAgyHubImpl() {
    if (loginRpcJob?.isCompleted == false || _isAuthBusy.value) return
    val revision = loginRevision.incrementAndGet()
    authReadRevision.incrementAndGet()
    val requestedRuntime = if (LocalServerManager.ownsAgyHub())
        ai.antigem.data.local.RuntimeEnvironments.current(application).id else null
    var origin = loginOrigin()
    var bound = requestedRuntime == null
    fun current() = loginRevision.get() == revision && if (requestedRuntime == null) {
        !LocalServerManager.ownsAgyHub() && loginOrigin() == origin
    } else {
        LocalServerManager.ownsAgyHub() &&
            ai.antigem.data.local.RuntimeEnvironments.current(application).id == requestedRuntime &&
            (!bound || loginOrigin() == origin)
    }
    _isAuthBusy.value = true
    agyBridgeService.updateAuthChecking(true)
    _agyLoginIssue.value = null
    _pendingLoginUrl.value = null

    loginRpcJob = backendScope.launch {
        try {
            if (!current()) return@launch
            if (requestedRuntime != null) {
                if (LocalServerManager.currentAgyHubRpcBinding(requestedRuntime) == null) {
                    ai.antigem.data.local.LocalAgentLifecycleSignal.userStart(
                        application, ai.antigem.domain.model.AgentKind.AGY, requestedRuntime,
                    )
                    _authFeedbackMessage.tryEmit(application.getString(R.string.agclio_agy_hub_starting))
                    val ready = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                        val startup = LocalServerManager.ensureAgyHubStarted(application, requestedRuntime)
                            ?: error(application.getString(R.string.agclio_agy_hub_runtime_unavailable))
                        startup.join()
                        if (LocalServerManager.currentAgyHubRpcBinding(requestedRuntime) == null && current()) {
                            LocalServerManager.agyHubPreviewStatus.first { status ->
                                !current() || (status.runtimeId == requestedRuntime &&
                                    (LocalServerManager.currentAgyHubRpcBinding(requestedRuntime) != null ||
                                        status.phase in setOf(LocalServerManager.AgyHubPreviewPhase.FAILED,
                                            LocalServerManager.AgyHubPreviewPhase.EXITED,
                                            LocalServerManager.AgyHubPreviewPhase.STOPPED)))
                            }
                        }
                        LocalServerManager.currentAgyHubRpcBinding(requestedRuntime) != null
                    } == true
                    if (!current()) return@launch
                    check(ready) {
                        LocalServerManager.agyHubStatusForRuntime(requestedRuntime).error
                            ?: application.getString(R.string.agclio_agy_hub_not_ready)
                    }
                }
                origin = loginOrigin()
                check(origin.runtimeId == requestedRuntime) { application.getString(R.string.agclio_agy_hub_runtime_changed) }
                bound = true
            }
            if (!current()) return@launch
            val pinned = AgyHubPinnedOperation.capture(origin.runtimeId, strictAccount = false)
            val managedLocal = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
            // Older external bridges still require their original confirmation path.
            val observe = if (managedLocal) null else agyBridgeService.captureManagedLoginConfirmation()
            if (!current()) return@launch
            _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_login_starting))
            val response = withContext(pinned) { agyHubClient.login(origin.hub) }
            val result = if (managedLocal) response.getOrThrow() else response.getOrNull()
            if (!current()) return@launch
            if (result?.signedIn == true) {
                finishHubLogin(origin.hub, ::current)
                return@launch
            }
            val verificationUrl = result?.verificationUrl
            val reason = result?.message
            if (verificationUrl != null || reason != null) {
                _agyLoginIssue.value = AgyLoginIssue(reason ?: application.getString(R.string.agclio_agy_hub_verification_detail), verificationUrl)
                return@launch
            }
            // A local Login response is not a second authentication state machine.
            // Report an unconfirmed result rather than silently clearing the UI;
            // the normal CLI status observation owns any later change.
            if (managedLocal) {
                _agyLoginIssue.value = AgyLoginIssue(application.getString(R.string.agclio_agy_hub_local_sign_in_unconfirmed))
                return@launch
            }
            val confirmed = when {
                result?.confirmationComplete == true -> false
                observe != null -> kotlinx.coroutines.withTimeoutOrNull(120_000L) { observe() } == true
                else -> awaitLegacyLogin(origin.hub, ::current)
            }
            if (!current()) return@launch
            if (confirmed) finishHubLogin(origin.hub, ::current)
            else _agyLoginIssue.value = AgyLoginIssue(application.getString(R.string.agclio_agy_hub_legacy_sign_in_unconfirmed))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (current()) _agyLoginIssue.value = AgyLoginIssue(failure.message ?: application.getString(R.string.agclio_agy_hub_sign_in_unconfirmed))
        } finally {
            val refresh = current() && _isAuthBusy.value && LocalServerManager.ownsAgyHub()
            clearLoginPresentation(revision)
            // Status events received during the login dialog may have been coalesced.
            if (refresh) checkAgyAuthStatus(userInitiated = false)
        }
    }
}

internal fun AgyChatBackend.logoutFromAgyHubImpl() {
    if (_isAuthBusy.value) return
    _isAuthBusy.value = true
    authReadRevision.incrementAndGet()

    backendScope.launch {
        val origin = loginOrigin()
        val hubUrl = origin.hub
        var refresh = false
        try {
            val pinned = AgyHubPinnedOperation.capture(origin.runtimeId, strictAccount = false)
            withContext(pinned) { agyHubClient.authLogout(hubUrl).getOrThrow() }
            refresh = loginOrigin() == origin
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (loginOrigin() == origin) _authFeedbackMessage.tryEmit(application.getString(R.string.agy_auth_sign_out_failed, e.message.orEmpty()))
        } finally {
            _isAuthBusy.value = false
            if (refresh && loginOrigin() == origin) checkAgyAuthStatus(userInitiated = true)
        }
    }
}

internal fun AgyChatBackend.refreshQuotaAfterRun(runtimeId: String?) {
    quotaAfterRunJobs.remove(runtimeId)?.cancel()
    val origin = queueOrigin(runtimeId)
    val pinned = runCatching { AgyHubPinnedOperation.capture(origin.runtimeId) }.getOrNull() ?: return
    quotaAfterRunJobs[runtimeId] = backendScope.launch(pinned) {
        delay(3_000)
        if (queueOrigin(runtimeId) != origin) return@launch
        agyHubClient.retrieveUserQuotaSummary(forceRefresh = true, hubUrl = origin.hub)
            .onSuccess { summary ->
                if (queueOrigin(runtimeId) == origin) cacheQuotaForOrigin(origin, summary)
            }
            .onFailure { Log.w("AgyQuota", "quota refresh after run failed: ${it.message}") }
    }
}

internal fun AgyChatBackend.cacheQuotaForOrigin(origin: QueueOrigin, summary: ai.antigem.domain.model.QuotaSummaryResponse) {
    synchronized(this) {
        if (queueOrigin() == origin && presentedOrigin == origin) {
            applyQuotaSummary(summary)
        } else origin.runtimeId?.let { id ->
            accountPresentations[id]?.takeIf { it.first == origin }?.let {
                accountPresentations[id] = origin to it.second.copy(summary = summary)
            }
        }
    }
}

internal fun AgyChatBackend.projectAccount(origin: QueueOrigin) {
    synchronized(this) {
        if (presentedOrigin == origin) return@synchronized
        presentedOrigin?.let { previous ->
            previous.runtimeId?.let { id ->
                accountPresentations[id] = previous to AccountPresentation(
                    _availableModels.value, _quotaSummary.value, _agyAuthInfo.value,
                    _userEmail.value, _selectedModelId.value)
            }
        }
        presentedOrigin = origin
        authReadRevision.incrementAndGet()
        resetQuotaState()
        val saved = origin.runtimeId?.let { accountPresentations[it] }?.takeIf { it.first == origin }?.second
        val diskCatalog = if (saved == null) bootCache.loadCatalog(cacheOriginKey(origin)) else null
        _availableModels.value = saved?.models ?: diskCatalog?.models.orEmpty()
        _agyAuthInfo.value = saved?.auth ?: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo(
            status = ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING)
        _userEmail.value = saved?.username ?: bootCache.loadUserEmail(cacheOriginKey(origin))
        _selectedModelId.value = saved?.modelId ?: diskCatalog?.selectedModelId.orEmpty()
        recomputeEnabledModels()
        saved?.summary?.let { applyQuotaSummary(it) }
        if (_availableModels.value.isEmpty()) restoreBridgeCatalogIfEmpty(origin)
    }
}

internal fun AgyChatBackend.rememberChatModelImpl(chatId: String, modelId: String) {
    if (chatId.isBlank() || modelId.isBlank()) return
    chatModels[chatId] = modelId
    if (_currentConversation.value?.id == chatId) _selectedModelId.value = modelId
}

/**
 * On opening a chat whose model was not picked in this session, the picker shows the model of its last reply
 * (as Claude / OpenCode chats do). Only for this chat: the saved default model is left as it is.
 */
internal fun AgyChatBackend.adoptChatModelFromHistory(chatId: String, msgs: List<ChatMessage>) {
    if (chatModels.containsKey(chatId)) return
    val lastModel = msgs.lastOrNull { it.role == MessageRole.ASSISTANT && !it.modelId.isNullOrBlank() }?.modelId ?: return
    val model = _availableModels.value.firstOrNull { it.id == lastModel || it.key == lastModel } ?: return
    rememberChatModel(chatId, model.id)
}

internal fun AgyChatBackend.selectModelImpl(modelId: String) {
    _currentConversation.value?.takeIf { it.agent == AgentKind.AGY }?.let { chatModels[it.id] = modelId }
    _selectedModelId.value = modelId
    pickedModelId = modelId
    _bridgeStatusMessage.value = null
    val conv = _currentConversation.value
    if (conv != null && conv.agent == AgentKind.AGY) {
        val updated = conv.copy(modelId = modelId)
        _currentConversation.value = updated
        _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
    }
    val modelObj = _availableModels.value.find { it.id == modelId || it.key == modelId }
    val modelKey = modelObj?.key ?: ""
    val modelName = modelObj?.displayName ?: ""
    backendScope.launch {
        authPrefs.savePreferredModel(modelId = modelId, modelKey = modelKey, displayName = modelName)
    }
}

internal fun AgyChatBackend.applyQuotaSummaryImpl(summary: ai.antigem.domain.model.QuotaSummaryResponse) {
    _quotaSummary.value = summary
    recomputeQuotas()
}

/**
 * Each model's quota from its group (the user's choice in the model picker, else the automatic one). A group
 * without a 5-hour limit (Argon) has none here: the pill falls back to its weekly limit, never a made-up 5h.
 */
internal fun AgyChatBackend.recomputeQuotas() {
    val summary = _quotaSummary.value ?: return
    val groups = ai.antigem.domain.model.AgyQuotaGroups.groups(summary)
    val overrides = ai.antigem.domain.model.ModelGroupPrefs.overrides(ai.antigem.domain.model.QuotaAgent.AGY).value
    val pill = ai.antigem.domain.model.ModelGroupPrefs.pillWindow(ai.antigem.domain.model.QuotaAgent.AGY).value
    _quotas.value = _availableModels.value.mapNotNull { model ->
        ai.antigem.domain.model.AgyQuotaGroups.groupOf(model, groups, overrides)?.toModelQuota(model.id, pill)
    }
}

internal fun AgyChatBackend.refreshQuotasImpl(force: Boolean, showToastFeedback: Boolean) {
    val origin = queueOrigin()
    if (LocalServerManager.ownsAgyHub() &&
        LocalServerManager.currentAgyHubRpcBinding(origin.runtimeId)?.loggedIn != true) return
    projectAccount(origin)
    val revision = quotaReadRevision.incrementAndGet()
    val pinned = runCatching { AgyHubPinnedOperation.capture(origin.runtimeId) }.getOrNull() ?: return
    backendScope.launch(pinned) {
        fun current() = queueOrigin() == origin && quotaReadRevision.get() == revision
        if (!current()) return@launch
        _isRefreshingModels.value = true
        var failureError: String? = null
        try {
            val hubUrl = origin.hub
            val quotasDeferred = async {
                val result = agyHubClient.retrieveUserQuotaSummary(forceRefresh = force, hubUrl = hubUrl)
                if (current()) result.getOrNull()?.let { applyQuotaSummary(it) }
                result.exceptionOrNull()?.message
            }
            val userJob = launch {
                val result = agyHubClient.getLocalUserInfo(hubUrl)
                if (current()) result.getOrNull()?.first?.takeIf { it.isNotBlank() }?.let {
                    _userEmail.value = it
                    bootCache.saveUserEmail(cacheOriginKey(origin), it)
                }
            }

            val modelsRes = agyHubClient.getAvailableModels(forceRefresh = force, hubUrl = hubUrl)
            if (!current()) return@launch

            if (modelsRes.isSuccess) {
                val models = modelsRes.getOrThrow()
                _availableModels.value = models
                if (models.isNotEmpty()) {
                    ai.antigem.data.remote.AgyHubClient.updateModelRegistry(models)
                    val currentSelected = _selectedModelId.value
                    val existingValidModel = if (currentSelected.isNotBlank()) {
                        models.find { it.id == currentSelected || it.key == currentSelected }
                    } else null

                    if (existingValidModel != null) {
                        // Current selection is already valid! Keep it and ensure canonical id
                        if (_selectedModelId.value != existingValidModel.id) {
                            _selectedModelId.value = existingValidModel.id
                        }
                    } else {
                        // First run or need to restore saved preference
                        val savedId = authPrefs.preferredModelId.firstOrNull()
                        val savedKey = authPrefs.preferredModelKey.firstOrNull()
                        val savedName = authPrefs.preferredModelName.firstOrNull()
                        if (!current()) return@launch

                        val matched = models.find {
                            (!savedKey.isNullOrBlank() && (it.key.equals(savedKey, ignoreCase = true) || it.id == savedKey)) ||
                            (!savedName.isNullOrBlank() && it.displayName.equals(savedName, ignoreCase = true)) ||
                            (!savedId.isNullOrBlank() && (it.id == savedId || it.key == savedId))
                        }

                        if (matched != null) {
                            _selectedModelId.value = matched.id
                            authPrefs.savePreferredModel(modelId = matched.id, modelKey = matched.key, displayName = matched.displayName)
                        } else {
                            _selectedModelId.value = (models.firstOrNull { it.isDefault } ?: models.first()).id
                        }
                    }
                } else {
                    _selectedModelId.value = ""
                }
                if (models.isNotEmpty()) {
                    bootCache.saveCatalog(cacheOriginKey(origin), models, _selectedModelId.value)
                }
                recomputeEnabledModels()
                recomputeQuotas()
            } else {
                failureError = modelsRes.exceptionOrNull()?.message
            }

            val quotaError = quotasDeferred.await()
            if (failureError == null) failureError = quotaError
            userJob.join()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.e("GeminiApp", "Error refreshing models & quotas from hub: ${e.javaClass.simpleName}")
            failureError = e.message
        } finally {
            if (quotaReadRevision.get() == revision) _isRefreshingModels.value = false
            if (current() && showToastFeedback) {
                withContext(Dispatchers.Main) {
                    if (failureError != null) {
                        val msg = if (failureError.contains("Connect", ignoreCase = true) || failureError.contains("failed to connect", ignoreCase = true)) {
                            application.getString(R.string.native_agy_toast_hub_unreachable, AuthPreferences.currentHubUrl)
                        } else {
                            application.getString(R.string.native_agy_toast_quota_refresh_failed, failureError)
                        }
                        ai.antigem.data.remote.DataUiBridge.showToast(msg, true, false)
                    } else {
                        ai.antigem.data.remote.DataUiBridge.showToast(application.getString(R.string.native_agy_toast_quota_refreshed), false, true)
                    }
                }
            }
        }
    }
}

internal fun AgyChatBackend.resetQuotaStateImpl() {
    quotaReadRevision.incrementAndGet()
    quotaAfterRunJobs.remove(presentedOrigin?.runtimeId)?.cancel()
    _isRefreshingModels.value = false
    _quotas.value = emptyList()
    _quotaSummary.value = null
}
