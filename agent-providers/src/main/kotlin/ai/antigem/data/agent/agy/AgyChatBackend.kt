package ai.antigem.data.agent.agy

import ai.antigem.core.resources.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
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

/**
 * Antigravity (agy --hub) chat backend: conversation sync, live trajectory stream, prompts, approvals,
 * auth, models and quotas. Moved out of ChatViewModel unchanged; it writes the on-screen chat state into [store].
 */
class AgyChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val authPrefs: AuthPreferences,
    private val store: ChatSessionStore,
    private val isNetworkConnectedProvider: () -> Boolean,
    private val onHubOnline: () -> Unit,
    private val uiHooks: ai.antigem.data.agent.AgentUiHooks = ai.antigem.data.agent.AgentUiHooks.NoOp
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.AGY

    private val _conversations = store.conversations
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _currentConversation = store.currentConversation
    override val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    private val _messages = store.messages
    // A send-now belongs to the visible feed until the native trajectory echoes its exact id.
    // Keep these local rows out of the shared transcript and its caches.
    private val pendingSupplements = MutableStateFlow<Map<QueueKey, ChatMessage>>(emptyMap())
    override val messages: StateFlow<List<ChatMessage>> = combine(
        _messages, _currentConversation, pendingSupplements
    ) { native, current, pending ->
        if (current == null || current.agent != AgentKind.AGY || current.acpProvider != null || pending.isEmpty()) native
        else {
            val origin = conversationQueueOrigin(current.id)
            withPendingAgySupplements(native, pending.filterKeys {
                it.conversation == current.id && it.origin == origin
            }.values.toList())
        }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    private val _conversationError = store.conversationError
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _userEmail = store.userEmail
    private val _attachments = store.attachments
    private val _terminatedToolDialog = store.terminatedToolDialog

    private fun isNetworkConnected(): Boolean = isNetworkConnectedProvider()

    val agyBridgeService = ai.antigem.data.remote.AgyBridgeService.instance
    val systemConnectionState: StateFlow<ai.antigem.data.remote.SystemConnectionState> = agyBridgeService.systemConnectionState
    val hubStatus: StateFlow<ai.antigem.data.remote.AgyHubStatus> = agyBridgeService.hubStatus
    val agyHubClient = ai.antigem.data.remote.AgyHubClient()
    val securityManager = AgySecuritySettingsManager(application, backendScope, agyHubClient, store)
    val trajectoryEngine = ai.antigem.domain.chat.TrajectoryEngine(application)

    private val _hasReceivedInitialSync = MutableStateFlow(false)
    val hasReceivedInitialSync: StateFlow<Boolean> = _hasReceivedInitialSync.asStateFlow()

    private val _isConversationsLoading = MutableStateFlow(true)
    val isConversationsLoading: StateFlow<Boolean> = _isConversationsLoading.asStateFlow()

    val artifacts: StateFlow<List<ai.antigem.domain.model.ArtifactSnapshot>> = trajectoryEngine.artifacts
    override val runState: StateFlow<ai.antigem.domain.model.AgentRunSnapshot> = trajectoryEngine.runState
    override val contextState: StateFlow<ai.antigem.domain.model.ContextWindowState> = trajectoryEngine.contextState
    override val sessionUsage: StateFlow<ai.antigem.domain.model.SessionUsageSummary> = trajectoryEngine.sessionUsage

    val pendingApprovals: StateFlow<List<PendingToolApproval>> = _messages.map { msgs ->
        msgs.filter { it.role == ai.antigem.domain.model.MessageRole.ASSISTANT }
            .flatMap { msg ->
                msg.toolCalls.filter { it.status == "PENDING_APPROVAL" && it.toolType != ai.antigem.domain.model.ToolType.ASK_CHOICE }
                    .distinctBy { it.trajectoryId to it.stepIndex }
                    .map { PendingToolApproval(it, msg.id) }
            }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    init {
        // the usage pill under a reply names its model, as the "Switched to …" divider does
        trajectoryEngine.modelDisplayName = { id ->
            _availableModels.value.firstOrNull { it.id == id || it.key == id }?.displayName?.takeIf { it.isNotBlank() } ?: id
        }
    }

    private val _enabledModelIds = MutableStateFlow<Set<String>?>(null)
    val enabledModelIds: StateFlow<Set<String>?> = _enabledModelIds.asStateFlow()

    private val _enabledModels = MutableStateFlow<List<AiModel>>(emptyList())
    val enabledModels: StateFlow<List<AiModel>> = _enabledModels.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow("")
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    /** The model the user last picked (the saved default); new chats start on it. */
    @Volatile private var pickedModelId = ""

    val preferredModelName: StateFlow<String> = authPrefs.preferredModelName
        .map { it ?: "" }
        .stateIn(backendScope, SharingStarted.Eagerly, "")

    private val _quotas = MutableStateFlow<List<ModelQuota>>(emptyList())
    val quotas: StateFlow<List<ModelQuota>> = _quotas.asStateFlow()

    private val _quotaSummary = MutableStateFlow<ai.antigem.domain.model.QuotaSummaryResponse?>(null)
    val quotaSummary: StateFlow<ai.antigem.domain.model.QuotaSummaryResponse?> = _quotaSummary.asStateFlow()

    private val bootCache = AgyBootCache(application)

    private fun cacheOriginKey(origin: QueueOrigin? = null): String {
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

    private fun restoreBootCache(origin: QueueOrigin? = null) {
        val key = cacheOriginKey(origin)
        if (_availableModels.value.isEmpty()) {
            bootCache.loadCatalog(key)?.let { cached ->
                _availableModels.value = cached.models
                ai.antigem.data.remote.AgyHubClient.updateModelRegistry(cached.models)
                if (_selectedModelId.value.isBlank() && cached.selectedModelId.isNotBlank()) {
                    _selectedModelId.value = cached.selectedModelId
                } else if (_selectedModelId.value.isBlank()) {
                    _selectedModelId.value = (cached.models.firstOrNull { it.isDefault } ?: cached.models.first()).id
                }
                recomputeEnabledModels()
            }
        }
        if (_userEmail.value.isNullOrBlank()) {
            bootCache.loadUserEmail(key)?.let { _userEmail.value = it }
        }
    }

    init {
        // moving a model to another quota group, or switching the pill between 5h and 7d, updates the pill right away
        ai.antigem.domain.model.ModelGroupPrefs.init(application)
        restoreBootCache()
        backendScope.launch {
            combine(
                ai.antigem.domain.model.ModelGroupPrefs.overrides(ai.antigem.domain.model.QuotaAgent.AGY),
                ai.antigem.domain.model.ModelGroupPrefs.pillWindow(ai.antigem.domain.model.QuotaAgent.AGY)
            ) { _, _ -> }.collect { recomputeQuotas() }
        }
    }

    private val _isLoadingConversation = MutableStateFlow(true)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    fun setModelEnabled(modelId: String, isEnabled: Boolean) {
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

    fun enableAllModels() {
        val allIds = _availableModels.value.map { it.id }.toSet()
        backendScope.launch {
            authPrefs.saveEnabledModelIds(allIds)
        }
    }

    private fun recomputeEnabledModels() {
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

    private val _bridgeStatusMessage = MutableStateFlow<String?>(null)
    val bridgeStatusMessage: StateFlow<String?> = _bridgeStatusMessage.asStateFlow()

    private val knownDaemonCascadeIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    // Creation is a lifecycle fact, not a conversation title. Retain drafts
    // across a failed first send until the Hub confirms creation.
    private val unstartedCascadeIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private fun hubRuntimeId(): String? = ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding()?.runtimeId
    private fun rememberCascadeOwner(id: String, runtime: String?): Boolean =
        runtime != null && nativeRuntimeId(id) == runtime
    fun nativeRuntimeId(id: String): String? =
        ai.antigem.data.local.LocalServerManager.agyHubCascadeRuntimeId(application, id)
    private fun localCascadeMatches(id: String, cloud: Boolean = false): Boolean {
        if (cloud || !ai.antigem.data.local.LocalServerManager.ownsAgyHub()) return true
        val manager = ai.antigem.data.local.LocalServerManager
        val owner = nativeRuntimeId(id) ?: return false
        if (manager.currentAgyHubRpcBinding(owner) != null) return true
        val active = manager.currentAgyHubRpcBinding() ?: return false
        if (ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, active.runtimeId)) {
            return runCatching { manager.observeAgyHubCascade(active, id, cloud = false) }.getOrDefault(false)
        }
        return false
    }
    private fun targetRuntime(conv: Conversation): String? {
        if (conv.isCloud || !ai.antigem.data.local.LocalServerManager.ownsAgyHub()) return null
        val owner = nativeRuntimeId(conv.id)
        val currentId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
        if (owner == null) return currentId
        if (ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding(owner) != null) return owner
        return if (ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, currentId)) currentId else owner
    }

    private fun checkCascadeOwner(conv: Conversation, newAllowed: Boolean, runtimeId: String? = targetRuntime(conv)) {
        if (conv.isCloud || !ai.antigem.data.local.LocalServerManager.ownsAgyHub()) return
        val owner = nativeRuntimeId(conv.id)
        check(runtimeId != null &&
            ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding(runtimeId) != null &&
            (if (owner != null) ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, runtimeId) else newAllowed)) {
            "AGY 会话所属环境尚未连接或无法确认，请恢复原环境。"
        }
    }
    @Volatile
    private var isPromptInFlight = false
    @Volatile
    private var hasSeenTurnActivity = false
    @Volatile
    private var hasStartedRunning = false

    private val _isServerOnline = MutableStateFlow<Boolean?>(null)
    val isServerOnline: StateFlow<Boolean?> = _isServerOnline.asStateFlow()

    private val _isReconnecting = MutableStateFlow(false)
    val isReconnecting: StateFlow<Boolean> = _isReconnecting.asStateFlow()

    private val _isBridgeOnline = MutableStateFlow<Boolean?>(null)
    val isBridgeOnline: StateFlow<Boolean?> = _isBridgeOnline.asStateFlow()

    private var bridgeHealthJob: Job? = null

    fun checkBridgeHealth() {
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

    private val _agyAuthInfo = MutableStateFlow(ai.antigem.data.remote.AgyHubClient.AgyAuthInfo(status = ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING))
    val agyAuthInfo: StateFlow<ai.antigem.data.remote.AgyHubClient.AgyAuthInfo> = _agyAuthInfo.asStateFlow()

    private val _isAuthBusy = MutableStateFlow(false)
    val isAuthBusy: StateFlow<Boolean> = _isAuthBusy.asStateFlow()

    private val _authFeedbackMessage = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 1)
    val authFeedbackMessage: SharedFlow<String> = _authFeedbackMessage.asSharedFlow()

    private val _pendingLoginUrl = MutableStateFlow<String?>(null)
    val pendingLoginUrl: StateFlow<String?> = _pendingLoginUrl.asStateFlow()

    fun clearPendingLoginUrl() {
        _pendingLoginUrl.value = null
    }

    /** Why agy refused the account after the Google sign-in; [verificationUrl] only when the account can fix it there. */
    data class AgyLoginIssue(val message: String, val verificationUrl: String? = null)

    private val _agyLoginIssue = MutableStateFlow<AgyLoginIssue?>(null)
    val agyLoginIssue: StateFlow<AgyLoginIssue?> = _agyLoginIssue.asStateFlow()

    fun clearAgyLoginIssue() {
        _agyLoginIssue.value = null
    }

    private var loginRpcJob: Job? = null
    private val loginRevision = java.util.concurrent.atomic.AtomicLong()
    private val authReadRevision = java.util.concurrent.atomic.AtomicLong()
    private val quotaReadRevision = java.util.concurrent.atomic.AtomicLong()

    // Login can legitimately change the account, but never the owning Hub.
    private fun loginOrigin() = queueOrigin().copy(account = 0, execution = 0)
    private var lastAuthCheckTimeMs = 0L

    fun onDrawerOpened() {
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

    fun cancelAgyLogin() {
        loginRevision.incrementAndGet()
        authReadRevision.incrementAndGet()
        loginRpcJob?.cancel()
        clearLoginPresentation(loginRevision.get())
        checkAgyAuthStatus(userInitiated = false)
    }

    /** [accountChanged]: the agy login was swapped; quotas and models are reloaded for the new account. */
    fun checkAgyAuthStatus(userInitiated: Boolean = false, accountChanged: Boolean = false) {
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
    private fun finishHubLogin(hubUrl: String, current: () -> Boolean) {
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
    private suspend fun awaitLegacyLogin(hubUrl: String, current: () -> Boolean): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(420_000L) {
            while (current()) {
                delay(3_000)
                if (!current()) break
                if (agyHubClient.getAuthStatus(hubUrl).getOrNull() == true) return@withTimeoutOrNull true
            }
            false
        } == true

    /** An active login already observes its originating endpoint. */
    fun onLoginCallbackForwarded() {
        if (_isAuthBusy.value) return
        if (LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) checkAgyAuthStatus()
        else observeExternalLegacyLogin()
    }

    private fun observeExternalLegacyLogin() {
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

    private fun clearLoginPresentation(revision: Long) {
        if (loginRevision.get() != revision) return
        _isAuthBusy.value = false
        _pendingLoginUrl.value = null
        agyBridgeService.clearNativeLoginFeedback()
        agyBridgeService.updateAuthChecking(false)
    }

    fun loginToAgyHub() {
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
                        _authFeedbackMessage.tryEmit("正在启动 AGY 原生服务…")
                        val ready = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                            val startup = LocalServerManager.ensureAgyHubStarted(application, requestedRuntime)
                                ?: error("当前环境未启用 AGY 或 Rust 宿主不可用。")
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
                                ?: "AGY 原生服务尚未就绪，请检查运行环境及服务状态。"
                        }
                    }
                    origin = loginOrigin()
                    check(origin.runtimeId == requestedRuntime) { "AGY 登录环境已切换。" }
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
                    _agyLoginIssue.value = AgyLoginIssue(reason ?: "需要验证账号后才能登录。", verificationUrl)
                    return@launch
                }
                // A local Login response is not a second authentication state machine.
                // Report an unconfirmed result rather than silently clearing the UI;
                // the normal CLI status observation owns any later change.
                if (managedLocal) {
                    _agyLoginIssue.value = AgyLoginIssue("AGY 原生登录尚未确认，请检查 Hub 返回的登录状态。")
                    return@launch
                }
                val confirmed = when {
                    result?.confirmationComplete == true -> false
                    observe != null -> kotlinx.coroutines.withTimeoutOrNull(120_000L) { observe() } == true
                    else -> awaitLegacyLogin(origin.hub, ::current)
                }
                if (!current()) return@launch
                if (confirmed) finishHubLogin(origin.hub, ::current)
                else _agyLoginIssue.value = AgyLoginIssue("登录尚未获得原生确认，请重新登录或检查 Hub 状态。")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current()) _agyLoginIssue.value = AgyLoginIssue(failure.message ?: "Hub 登录未获确认。")
            } finally {
                val refresh = current() && _isAuthBusy.value && LocalServerManager.ownsAgyHub()
                clearLoginPresentation(revision)
                // Status events received during the login dialog may have been coalesced.
                if (refresh) checkAgyAuthStatus(userInitiated = false)
            }
        }
    }

    fun logoutFromAgyHub() {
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

    private val _activeInstances = MutableStateFlow<List<ai.antigem.data.remote.AgyActiveInstance>>(emptyList())
    val activeInstances: StateFlow<List<ai.antigem.data.remote.AgyActiveInstance>> = _activeInstances.asStateFlow()

    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        _activeInstances,
        _conversations
    ) { instances, convs ->
        instances.isNotEmpty() || convs.any { it.isRunning || it.notFullyIdle || it.hasActivity }
    }.stateIn(backendScope, SharingStarted.WhileSubscribed(5000), false)

    // Conversation running & background states derived from the sidebar summary stream (_conversations) and the
    // open chat's live stream (StreamAgentStateUpdates). Both use the hub rule (`status == RUNNING`) for running,
    // and `!fullyIdle` / `hasActivity` for background work. Without a stream frame yet, the summary decides.
    private data class StreamRunState(val conversationId: String, val loopRunning: Boolean, val fullyIdle: Boolean)
    private val _streamRun = MutableStateFlow<StreamRunState?>(null)

    private val quotaAfterRunJobs = mutableMapOf<String?, Job>()

    init {
        // The last running chat in each environment owns its own quota refresh.
        backendScope.launch {
            fun owner(id: String): String? =
                if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) nativeRuntimeId(id) else null
            var previous = emptySet<String?>()
            combine(_conversations, _streamRun) { chats, stream ->
                buildSet<String?> {
                    chats.filter { it.isRunning }.forEach { add(owner(it.id)) }
                    stream?.takeIf { it.loopRunning }?.let { add(owner(it.conversationId)) }
                }
            }.distinctUntilChanged().collect { running ->
                (previous - running).forEach { id ->
                    if (id != null || !ai.antigem.data.local.LocalServerManager.ownsAgyHub())
                        refreshQuotaAfterRun(id)
                }
                previous = running
            }
        }
    }

    private fun refreshQuotaAfterRun(runtimeId: String?) {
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

    // A just-sent (not queued) message shows the chat as running right away, until the stream confirms it
    // (the hub web UI does the same), so the Send button turns into Stop at once.
    private data class OptimisticSend(val conversationId: String, val tag: String)
    private val _optimisticSend = MutableStateFlow<OptimisticSend?>(null)
    private var optimisticTimeoutJob: Job? = null

    val isCurrentChatActivelyRunning: StateFlow<Boolean> = combine(
        _conversations,
        _currentConversation,
        systemConnectionState,
        _streamRun,
        _optimisticSend
    ) { convList, current, conn, stream, optimistic ->
        val curId = current?.id ?: return@combine false
        if (!conn.isHubOnline) return@combine false
        if (optimistic?.conversationId == curId) return@combine true
        stream?.takeIf { it.conversationId == curId }?.loopRunning
            ?: (convList.find { it.id == curId } ?: current).isRunning
    }.distinctUntilChanged()
    .stateIn(backendScope, SharingStarted.Eagerly, false)

    val isCurrentChatBackgroundActive: StateFlow<Boolean> = combine(
        combine(_conversations, _currentConversation, ::Pair),
        systemConnectionState,
        _activeInstances,
        _streamRun,
        isCurrentChatActivelyRunning
    ) { (convList, current), conn, instances, stream, activelyRunning ->
        val curId = current?.id ?: return@combine false
        val conv = convList.find { it.id == curId } ?: current
        val activeInst = instances.find { it.conversationId == curId }
        val streamBusy = stream?.takeIf { it.conversationId == curId }?.let { !it.fullyIdle } == true
        // a summary still RUNNING while the loop is idle is background work (subagents, background tasks)
        conn.isHubOnline && !activelyRunning &&
            (streamBusy || conv.isRunning || conv.notFullyIdle || conv.hasActivity || activeInst != null)
    }.distinctUntilChanged()
    .stateIn(backendScope, SharingStarted.Eagerly, false)

    // ---- queued messages (sent while the agent was working; the daemon delivers them when it is done)
    private val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()
    // queued sends from this app the daemon's queue does not list yet: chat id → (client tag → entry)
    private val localQueued = java.util.concurrent.ConcurrentHashMap<String, LinkedHashMap<String, ai.antigem.domain.model.QueuedMessage>>()
    // Never hide a native queued entry just because an operation was sent.
    // An ambiguous promotion is not retried: the first send may already have been accepted.
    private data class QueueOrigin(val hub: String, val bridge: String, val host: String?,
        val generation: Long?, val account: Long, val execution: Long, val runtimeId: String?)
    private data class QueueKey(val origin: QueueOrigin, val conversation: String, val message: String)
    private val queueActions = java.util.concurrent.ConcurrentHashMap.newKeySet<QueueKey>()
    private val promotedOrUncertain = java.util.concurrent.ConcurrentHashMap.newKeySet<QueueKey>()

    private fun queueOrigin(runtimeId: String? = null): QueueOrigin {
        val manager = ai.antigem.data.local.LocalServerManager
        val status = runtimeId?.let(manager::agyHubStatusForRuntime) ?: manager.agyHubPreviewStatus.value
        val local = manager.ownsAgyHub()
        return QueueOrigin(
            if (local && status.port != null) "http://127.0.0.1:${status.port}" else AuthPreferences.currentHubUrl,
            AuthPreferences.currentBridgeHttpUrl, status.hostGeneration, status.generation, status.accountRevision,
            if (local) 0L else ai.antigem.data.remote.AgyAccounts.executionGeneration,
            if (local) status.runtimeId else null)
    }

    private fun conversationQueueOrigin(id: String): QueueOrigin = queueOrigin(nativeRuntimeId(id))

    fun conversationSecurityProject(conversation: Conversation?): AgyHubClient.ProjectItem? =
        securityManager.projectFor(conversation, unstarted = conversation?.id in unstartedCascadeIds)

    fun canConfigureConversationSecurity(conversation: Conversation?): Boolean =
        securityManager.settingsMatchConversation(conversation, unstarted = conversation?.id in unstartedCascadeIds)

    /** Read-only projection of model variants and the currently bound Hub security settings. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> {
        val reasoning = enabledModels.map { models ->
            val variants = agyReasoningVariants(models, modelId)
            if (variants.isEmpty()) null else AgentControl("reasoning-model", "推理", modelId,
                variants.map { AgentControlChoice(it.model.id, it.tierLabel.ifBlank { it.model.displayName }) },
                category = "thought_level")
        }.distinctUntilChanged()
        val hubTarget = combine(
            authPrefs.agyHubUrl.distinctUntilChanged(), authPrefs.observeRemoteMode(),
            LocalServerManager.agyHubPreviewStatus.map { status ->
                listOf(status.phase, status.runtimeId, status.generation, status.accountRevision, status.port, status.hostGeneration)
            }.distinctUntilChanged(),
            LocalServerManager.rustHostStatus.map { LocalServerManager.rustHostConnection().generation }.distinctUntilChanged()
        ) { url, remote, status, host -> listOf(url, remote, status, host) }.distinctUntilChanged()
        val security = hubTarget.flatMapLatest {
            flow<List<AgentControl>> {
                // The pinned RPC resolves the actual local port. The settings manager
                // takes the configured endpoint identity, not the transient RPC address.
                if (LocalServerManager.ownsAgyHub() && LocalServerManager.currentAgyHubRpcBinding() == null) {
                    emit(emptyList())
                    return@flow
                }
                val url = AuthPreferences.currentHubUrl
                // Join the initial settings read so we never expose an old account snapshot,
                // but avoid clearing and blocking when settings for the active Hub are already loaded
                // (e.g. while sliding between AGY model reasoning tiers).
                if (securityManager.globalSecuritySettings.value == null) {
                    emit(emptyList())
                    securityManager.loadSecurityAndProjectSettings(url).join()
                } else {
                    securityManager.loadSecurityAndProjectSettings(url)
                }
                val settings = combine(currentConversation, securityManager.globalSecuritySettings, securityManager.projectsList) { conv, global, _ ->
                    if (AuthPreferences.currentHubUrl != url || !canConfigureConversationSecurity(conv)) null
                    else global?.let { conversationSecurityProject(conv) to it }
                }.distinctUntilChanged()
                val permissions = settings.map { pair ->
                    pair?.let { (project, global) ->
                        val inherited = project != null &&
                            project.autoExecutionPolicy == null &&
                            project.fileAccessPolicy == null
                        listOf(
                            project?.id,
                            inherited,
                            project?.autoExecutionPolicy ?: global.autoExecutionPolicy,
                            project?.fileAccessPolicy ?: global.nonWorkspaceFileAccessPolicy
                        )
                    }
                }.distinctUntilChanged().flatMapLatest { effective -> flow {
                    // Do not combine the new project's review state with the old project's permission catalog.
                    emit(null as AgentControl?)
                    if (effective == null) return@flow
                    val projectId = effective[0] as String?
                    val inherited = effective[1] as Boolean
                    val command = effective[2] as String?
                    val fileAccess = effective[3] as String?
                    val catalog = try {
                        RustPermissionManager.catalog(source = "agy-hub", agyHubContext = org.json.JSONObject()
                            .put("hasGlobal", true)
                            .put("hasProject", projectId != null)
                            .put("inherited", inherited)
                            .put("autoExecutionPolicy", command)
                            .put("fileAccessPolicy", fileAccess))
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { null } ?: return@flow
                    val options = catalog.shortcuts
                    val title = if (projectId != null) {
                        if (catalog.customPreset) "权限 · 自定义" else "权限"
                    } else if (catalog.customPreset) "权限 · 全局自定义" else "权限 · 全局"
                    emit(AgentControl("permission", title, options.firstOrNull { it.selected }?.id,
                        options.map { option ->
                            when (option.id) {
                                "wide" -> AgentControlChoice(option.id,
                                    application.getString(R.string.quick_permission_extended),
                                    application.getString(R.string.quick_permission_extended_description))
                                "auto" -> AgentControlChoice(option.id,
                                    application.getString(R.string.quick_permission_complete),
                                    application.getString(R.string.quick_permission_complete_description))
                                else -> AgentControlChoice(option.id, option.id, permissionKind = option.kind)
                            }
                        }, category = "permission", scope = if (projectId == null) AgentControlScope.GLOBAL else AgentControlScope.WORKSPACE,
                        confirmedWrite = true, placement = AgentControlPlacement.QUICK,
                        quickChoiceIds = setOf("manual", "smart", "auto")))
                } }
                emitAll(permissions.map { permission -> listOfNotNull(permission).filter { it.choices.isNotEmpty() } })
            }
        }
        return combine(reasoning, security) { effort, controls -> listOfNotNull(effort) + controls }
    }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val conv = currentConversation.value
        if (conv?.id != conversationId || (conv != null && (conv.agent != kind || conv.acpProvider != null || conv.paseo)) ||
            selectedModelId.value != modelId || optionId != "reasoning-model") return
        if (agyReasoningVariants(enabledModels.value, modelId).any { it.model.id == choiceId }) selectModel(choiceId)
    }

    override fun confirmedChatOptionsScope(): Any? {
        val conv = currentConversation.value
        if (!canConfigureConversationSecurity(conv)) return null
        return Triple(queueOrigin(), conv?.workspaceUri, conversationSecurityProject(conv)?.id)
    }

    override fun selectConfirmedChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String,
                                           onComplete: (Boolean) -> Unit) {
        val conv = currentConversation.value
        if (conv?.id != conversationId || (conv != null && (conv.agent != kind || conv.acpProvider != null || conv.paseo)) ||
            selectedModelId.value != modelId || !canConfigureConversationSecurity(conv)) {
            onComplete(false)
            return
        }
        val project = conversationSecurityProject(conv)
        when (optionId) {
            "permission" -> if (choiceId in setOf("inherit", "manual", "smart", "wide", "auto"))
                securityManager.applySecurityPreset(project, choiceId, onComplete) else onComplete(false)
            "review" -> if (choiceId in setOf("ARTIFACT_REVIEW_MODE_ALWAYS", "ARTIFACT_REVIEW_MODE_AUTO", "ARTIFACT_REVIEW_MODE_TURBO")) {
                if (project != null) securityManager.updateProjectReview(project, choiceId, onComplete)
                else securityManager.updateGlobalArtifactReviewMode(choiceId, onComplete)
            } else onComplete(false)
            else -> onComplete(false)
        }
    }

    private data class AccountPresentation(
        val models: List<AiModel>,
        val summary: ai.antigem.domain.model.QuotaSummaryResponse?,
        val auth: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo,
        val username: String?,
        val modelId: String
    )
    private val accountPresentations = mutableMapOf<String, Pair<QueueOrigin, AccountPresentation>>()
    private var presentedOrigin: QueueOrigin? = null

    @Synchronized
    private fun cacheQuotaForOrigin(origin: QueueOrigin, summary: ai.antigem.domain.model.QuotaSummaryResponse) {
        if (queueOrigin() == origin && presentedOrigin == origin) {
            applyQuotaSummary(summary)
        } else origin.runtimeId?.let { id ->
            accountPresentations[id]?.takeIf { it.first == origin }?.let {
                accountPresentations[id] = origin to it.second.copy(summary = summary)
            }
        }
    }

    @Synchronized
    private fun projectAccount(origin: QueueOrigin) {
        if (presentedOrigin == origin) return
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
        saved?.summary?.let(::applyQuotaSummary)
    }

    val connectionState: StateFlow<ai.antigem.data.remote.BridgeConnectionState> = combine(_isServerOnline, isCurrentChatActivelyRunning) { online, streaming ->
        when {
            online == false -> ai.antigem.data.remote.BridgeConnectionState.OFFLINE_ERROR
            streaming -> ai.antigem.data.remote.BridgeConnectionState.STREAMING
            online == true -> ai.antigem.data.remote.BridgeConnectionState.CONNECTED_READY
            else -> ai.antigem.data.remote.BridgeConnectionState.CONNECTING
        }
    }.stateIn(backendScope, SharingStarted.Eagerly, ai.antigem.data.remote.BridgeConnectionState.CONNECTING)

    private var streamingJob: Job? = null
    private var persistentStreamJob: Job? = null
    @Volatile private var activeStreamConversationId: String? = null
    @Volatile private var currentTurnStartStep: Int = 0
    @Volatile private var totalStepsCount: Int = 0
    @Volatile private var currentAssistantMsgId: String? = null
    @Volatile private var currentTrajectoryId: String = ""

    private fun clearHubRunningState() {
        val local = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
        val runtimeId = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value.runtimeId
        fun affected(chat: Conversation): Boolean =
            chat.agent == AgentKind.AGY && chat.acpProvider == null && !chat.paseo &&
                (!local || nativeRuntimeId(chat.id) == runtimeId)
        _conversations.update { chats ->
            chats.map { if (it.isRunning && affected(it)) it.copy(isRunning = false) else it }
        }
        _currentConversation.update { chat ->
            if (chat != null && chat.isRunning && affected(chat)) chat.copy(isRunning = false) else chat
        }
    }

    /** Starts hub monitoring, conversation sync and auth checks (formerly ChatViewModel.init). */
    fun start() {
        backendScope.launch {
            ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collect {
                if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) projectAccount(queueOrigin())
            }
        }
        // 1. Hub status live monitoring via WebSocket
        backendScope.launch {
            while (currentCoroutineContext().isActive) {
                try {
                    val wsUrl = AuthPreferences.currentBridgeWsUrl
                    agyBridgeService.monitorHubStatus(wsUrl).collect { status ->
                        // the bridge answers: learn its version (the app warns when it differs from the app's)
                        val native = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
                        if (!native) {
                            ai.antigem.data.remote.BridgeInfo.refreshVersionIfUnknown()
                        } else {
                            _isBridgeOnline.value = systemConnectionState.value.isBridgeOnline
                        }
                        when (status.status) {
                            "online" -> {
                                _isServerOnline.value = true
                                if (!native) _isBridgeOnline.value = true
                                _conversationError.value = null
                                // Transport readiness alone is not an account confirmation.
                                // Let the native account event resume scoped history and streams.
                                if (native && LocalServerManager.currentAgyHubRpcBinding()?.loggedIn == null)
                                    return@collect
                                syncAgyConversations(force = true)
                                val curConv = _currentConversation.value
                                val curId = curConv?.id
                                if (!curId.isNullOrBlank() && curId != "new" && curConv.agent == AgentKind.AGY &&
                                    curConv.acpProvider == null && !curConv.paseo && curConv.title != "New Chat" &&
                                    (!native || curConv.isCloud || nativeRuntimeId(curId) == hubRuntimeId())) {
                                    _conversationError.value = null
                                    _isLoadingConversation.value = true
                                    startPersistentStream(curId)
                                }
                                checkAgyAuthStatus(userInitiated = false)
                                // Local auth completion refreshes models/quotas once;
                                // don't race it with another startup request.
                                if (!native) refreshQuotas()
                                onHubOnline()
                            }
                            "starting" -> {
                                _isServerOnline.value = false
                                if (!native) _isBridgeOnline.value = true
                                _conversationError.value = null
                                _isConversationsLoading.value = true
                            }
                            "error" -> {
                                _isServerOnline.value = false
                                _isConversationsLoading.value = false
                                _conversationError.value = "Antigravity Hub failed to start: ${status.error ?: "Check server logs"}"
                            }
                            "stopped" -> {
                                _isServerOnline.value = false
                                if (!native) _isBridgeOnline.value = true
                                clearHubRunningState()
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    _isServerOnline.value = false
                    _isBridgeOnline.value = false
                    agyBridgeService.resetState()
                    ai.antigem.data.remote.BridgeInfo.reset()
                    delay(1000)
                }
            }
        }

        backendScope.launch {
            agyBridgeService.loginUrlEvents.collect { url ->
                if (url.isNotBlank() && (!ai.antigem.data.local.LocalServerManager.ownsAgyHub() || _isAuthBusy.value)) {
                    _pendingLoginUrl.value = url
                    if (!_agyAuthInfo.value.isLoggedIn &&
                        !ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                        !ai.antigem.data.remote.RemoteServerManager.usesManagedRustAgy()) {
                        observeExternalLegacyLogin()
                    }
                }
            }
        }

        // The agy account changed (switched in Settings, or a terminal): agy already uses the
        // new login, so ask it now instead of waiting for the next check. collectLatest: a burst becomes one check.
        backendScope.launch {
            agyBridgeService.agyAccountEvents.collectLatest {
                delay(300)
                checkAgyAuthStatus(userInitiated = false, accountChanged = true)
            }
        }
        ai.antigem.data.remote.AgyAccounts.replyRunning = replyRunning@{
            if (!AuthPreferences.currentRemoteMode && ai.antigem.data.agent.acp.AcpChatBackend.get(application).sessions.value.values.any {
                it.busy && it.transcript.provider.id == "agy"
            }) return@replyRunning true
            _activeInstances.value.isNotEmpty() || _conversations.value.any { it.isRunning || it.notFullyIdle || it.hasActivity } ||
                _streamRun.value?.let { it.loopRunning || !it.fullyIdle } == true
        }
        ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime = { runtimeId ->
            // Unknown owners are still treated conservatively; known work in
            // another environment must not block this environment.
            fun belongs(id: String): Boolean = nativeRuntimeId(id)?.let { it == runtimeId } ?: true
            ai.antigem.data.agent.acp.AcpChatBackend.get(application).sessions.value.values.any {
                it.transcript.provider.id == "agy" && it.transcript.runtimeId == runtimeId &&
                    (it.busy || it.generating)
            } || _activeInstances.value.any { belongs(it.conversationId) } ||
                _conversations.value.any {
                    (it.isRunning || it.notFullyIdle || it.hasActivity) && belongs(it.id)
                } || _streamRun.value?.let {
                    belongs(it.conversationId) && (it.loopRunning || !it.fullyIdle)
                } == true
        }

        backendScope.launch {
            val savedId = authPrefs.preferredModelId.firstOrNull()
            val savedKey = authPrefs.preferredModelKey.firstOrNull()
            val initial = savedId ?: savedKey ?: ""
            if (initial.isNotBlank() && _selectedModelId.value.isBlank()) {
                _selectedModelId.value = initial
            }
            if (initial.isNotBlank() && pickedModelId.isBlank()) pickedModelId = initial

        }

        backendScope.launch {
            authPrefs.enabledModelIds.collect { ids ->
                _enabledModelIds.value = ids
                recomputeEnabledModels()
            }
        }

        // Keep active conversation title and summary live-synced when conversation list updates
        backendScope.launch {
            _conversations.collect { convList ->
                val activeId = _currentConversation.value?.id ?: return@collect
                val activeInList = convList.find { it.id == activeId } ?: return@collect
                val curr = _currentConversation.value ?: return@collect
                val newTitle = if (activeInList.title.isNotBlank() &&
                    activeInList.title != "Conversation" &&
                    activeInList.title != "New Chat") {
                    activeInList.title
                } else {
                    curr.title
                }
                if (newTitle != curr.title) {
                    _currentConversation.value = curr.copy(
                        title = newTitle,
                        summary = activeInList.summary ?: curr.summary
                    )
                }
            }
        }

        // Periodic auto-reconnect monitor for Hub RPC streams & Bridge (every 20 seconds)
        backendScope.launch {
            delay(20_000)
            while (currentCoroutineContext().isActive) {
                if (!ai.antigem.data.local.LocalServerManager.ownsAgyHub()) checkBridgeHealth()
                if (agyBridgeService.hubStatus.value.status != "starting") {
                    if (_isServerOnline.value == true && syncJob?.isActive != true) {
                        android.util.Log.d("ChatViewModel", "Periodic check: reconnecting hub streams...")
                        syncAgyConversations(force = false)
                    }
                }
                delay(20_000)
            }
        }

        // Native Hub status emits the first auth refresh when ready.
        if (!ai.antigem.data.local.LocalServerManager.ownsAgyHub()) checkAgyAuthStatus(userInitiated = false)
    }

    fun refreshActiveInstances() {
        backendScope.launch {
            try {
                val httpUrl = AuthPreferences.currentBridgeHttpUrl
                val res = agyBridgeService.fetchActiveInstances(httpUrl)
                if (res.isSuccess) {
                    _activeInstances.value = res.getOrThrow()
                }
            } catch (e: Exception) {
                android.util.Log.w("GeminiApp", "refreshActiveInstances failed: ${e.message}")
            }
        }
    }

    fun terminateInstance(conversationId: String) {
        backendScope.launch {
            val httpUrl = AuthPreferences.currentBridgeHttpUrl
            val ok = if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) {
                val result = agyHubClient.cancelCascadeInvocation(conversationId, AuthPreferences.currentHubUrl)
                result.onFailure { uiHooks.onErrorMessage(it.message ?: "AGY task cancellation failed") }.isSuccess
            } else agyBridgeService.terminateInstance(conversationId, httpUrl)
            if (ok) {
                _activeInstances.value = _activeInstances.value.filter { it.conversationId != conversationId }
            }
        }
    }

    private var syncJob: Job? = null
    private var cloudSyncJob: Job? = null
    private val summariesLock = Any()

    /**
     * Keeps the Antigravity cloud chats (Remote Agents) in the chat list, next to the hub's own. Quietly does nothing
     * for an account or hub without cloud agents.
     */
    @Volatile private var cloudSyncHealthy = false

    private fun syncCloudConversations(force: Boolean) {
        // the cloud project list loaded (the hub is ready for cloud calls): restart a cloud list that never got going
        AgyCloud.onAvailable = { if (!cloudSyncHealthy) syncCloudConversations(force = true) }
        // Settings → Antigravity → Cloud agents switched on or off
        AgyCloud.onEnabledChanged = { syncCloudConversations(force = true) }
        if (!AgyCloud.enabled.value) {
            // off: no cloud calls to the hub, and no cloud chats in the list (the open one stays until left)
            cloudSyncJob?.cancel()
            cloudSyncJob = null
            cloudSyncHealthy = false
            val activeId = _currentConversation.value?.id
            synchronized(summariesLock) {
                val all = _conversations.value
                if (all.any { it.isCloud && it.id != activeId }) {
                    _conversations.value = all.filter { !it.isCloud || it.id == activeId }
                }
            }
            return
        }
        if (!force && cloudSyncJob?.isActive == true) return
        cloudSyncJob?.cancel()
        cloudSyncHealthy = false
        cloudSyncJob = backendScope.launch {
            var backoff = 15_000L
            var warmups = 0
            while (currentCoroutineContext().isActive) {
                try {
                    agyHubClient.subscribeToSummaries(AuthPreferences.currentHubUrl, cloud = true).collect { update ->
                        backoff = 15_000L
                        cloudSyncHealthy = true
                        val activeId = _currentConversation.value?.id
                        val byId = synchronized(summariesLock) {
                            val map = _conversations.value.associateBy { it.id }.toMutableMap()
                            for (id in update.removedIds) {
                                if (map[id]?.isCloud == true && (id != activeId || _messages.value.isEmpty())) {
                                    map.remove(id)
                                    knownDaemonCascadeIds.remove(id)
                                }
                            }
                            for (c in update.updated) {
                                map[c.id] = c
                                knownDaemonCascadeIds.add(c.id)
                            }
                            _conversations.value = map.values.sortedByDescending { it.updatedAt }
                            map
                        }
                        // the open cloud chat follows its title and running state
                        val curr = _currentConversation.value
                        val fresh = activeId?.let { byId[it] }
                        if (curr != null && fresh != null && fresh.isCloud && curr.id == fresh.id) {
                            val title = fresh.title.takeIf { it.isNotBlank() && it != "Conversation" && it != "New Chat" } ?: curr.title
                            if (title != curr.title || curr.isRunning != fresh.isRunning || curr.notFullyIdle != fresh.notFullyIdle) {
                                _currentConversation.value = curr.copy(
                                    title = title, isRunning = fresh.isRunning, notFullyIdle = fresh.notFullyIdle,
                                    hasActivity = fresh.hasActivity, cloudProjectId = curr.cloudProjectId ?: fresh.cloudProjectId
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) break
                    val msg = e.message.orEmpty()
                    android.util.Log.w("AgyCloud", "cloud chat list: $msg")
                    cloudSyncHealthy = false
                    // no cloud agents for this account / hub: stop asking
                    if (msg.contains("PERMISSION_DENIED", true) || msg.contains("unimplemented", true)) break
                    // the hub is still starting (account switches not loaded): ask again soon
                    if (AgyCloud.isWarmingUp(msg) && warmups < 60) {
                        warmups++
                        delay(3_000L)
                        continue
                    }
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
            }
        }
    }

    fun syncAgyConversations(force: Boolean = false) {
        if (LocalServerManager.ownsAgyHub() &&
            LocalServerManager.currentAgyHubRpcBinding()?.let { it.loggedIn == null } == true) return
        syncCloudConversations(force)
        if (!force && syncJob?.isActive == true) return
        syncJob?.cancel()
        syncJob = backendScope.launch {
            _isConversationsLoading.value = true
            while (currentCoroutineContext().isActive) {
                try {
                    val hubUrl = AuthPreferences.currentHubUrl
                    val origin = queueOrigin()
                    val runtime = hubRuntimeId()
                    var lastProjectPaths: Set<String>? = null
                    agyHubClient.subscribeToSummaries(hubUrl).collect { update ->
                        if (queueOrigin() != origin) return@collect
                        val activeId = _currentConversation.value?.id
                        // the cloud chats' list (syncCloudConversations) writes the same list: one at a time
                        val (currentMap, sortedConvs) = synchronized(summariesLock) {
                            val currentMap = _conversations.value.associateBy { it.id }.toMutableMap()

                            // Remove empty, deleted, or abandoned sessions
                            for (delId in update.removedIds) {
                                val removed = currentMap[delId]
                                if (removed != null && !removed.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub() && nativeRuntimeId(delId) != runtime) continue
                                if (delId != activeId || _messages.value.isEmpty()) {
                                    currentMap.remove(delId)
                                    // the open chat stays known: one with only a voice call has no steps, so the hub lists
                                    // it as empty, but it exists there and starting it again fails ("already exists")
                                    if (delId != activeId) knownDaemonCascadeIds.remove(delId)
                                }
                            }

                            // Add or update valid conversations
                            for (conv in update.updated) {
                                // a cloud chat the hub lists itself, while cloud agents are off in Settings
                                if (conv.isCloud && !AgyCloud.enabled.value && conv.id != activeId) continue
                                if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                                    !rememberCascadeOwner(conv.id, runtime)) continue
                                currentMap[conv.id] = conv
                                knownDaemonCascadeIds.add(conv.id)
                            }

                            val sortedConvs = currentMap.values.sortedByDescending { it.updatedAt }
                            _conversations.value = sortedConvs
                            currentMap to sortedConvs
                        }
                        // cloud chats run in Google's VM: their folders are not projects on this machine
                        val projectConversations = sortedConvs.filterNot { it.isCloud }
                            .distinctBy { it.workspaceUri }.filter { it.workspaceUri.isNotBlank() }
                        val projectPaths = projectConversations.mapTo(HashSet()) { it.workspaceUri }
                        if (lastProjectPaths != projectPaths) {
                            ai.antigem.data.daemon.IdeDaemonManager.loadProjects(projectConversations)
                            lastProjectPaths = projectPaths
                        }

                        // Automatically synchronize active conversation title and metadata from daemon
                        if (activeId != null) {
                            val activeInMap = currentMap[activeId]
                            val curr = _currentConversation.value
                            if (activeInMap != null && curr != null && curr.id == activeId) {
                                val newTitle = if (activeInMap.title.isNotBlank() &&
                                    activeInMap.title != "Conversation" &&
                                    activeInMap.title != "New Chat") {
                                    activeInMap.title
                                } else {
                                    curr.title
                                }
                                val newWorkspaceUri = curr.workspaceUri.ifBlank { activeInMap.workspaceUri }
                                if (newTitle != curr.title ||
                                    newWorkspaceUri != curr.workspaceUri ||
                                    curr.isRunning != activeInMap.isRunning ||
                                    curr.notFullyIdle != activeInMap.notFullyIdle ||
                                    curr.hasActivity != activeInMap.hasActivity ||
                                    (activeInMap.stepCount > curr.stepCount)) {
                                    _currentConversation.value = curr.copy(
                                        title = newTitle,
                                        summary = activeInMap.summary ?: curr.summary,
                                        workspaceUri = newWorkspaceUri,
                                        stepCount = if (activeInMap.stepCount > 0) activeInMap.stepCount else curr.stepCount,
                                        isRunning = activeInMap.isRunning,
                                        notFullyIdle = activeInMap.notFullyIdle,
                                        hasActivity = activeInMap.hasActivity
                                    )
                                }
                            }
                        }
                        _hasReceivedInitialSync.value = true
                        if (systemConnectionState.value.isBridgeOnline) {
                            _isServerOnline.value = true
                            _isBridgeOnline.value = true
                        }
                        _conversationError.value = null
                        _isConversationsLoading.value = false
                        if (!_agyAuthInfo.value.isLoggedIn || _agyAuthInfo.value.status == ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.OFFLINE || _agyAuthInfo.value.status == ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING) {
                            checkAgyAuthStatus(userInitiated = false)
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) {
                        break
                    }
                    android.util.Log.e("ChatViewModel", "subscribeToSummaries failed: ${e.message}")
                    _isServerOnline.value = false
                    clearHubRunningState()
                    val rawErr = e.message ?: "Connection failed"
                    val helpfulMsg = if (rawErr.contains("Connect", ignoreCase = true) || rawErr.contains("Failed to connect", ignoreCase = true)) {
                        "Cannot connect to Antigravity Hub (${AuthPreferences.currentHubUrl}). Make sure 'agy --hub' is running."
                    } else {
                        "Antigravity Hub unreachable: $rawErr"
                    }
                    val isStarting = agyBridgeService.hubStatus.value.status == "starting"
                    if (_conversations.value.isEmpty() && !isStarting) {
                        _conversationError.value = helpfulMsg
                        _isConversationsLoading.value = false
                    } else if (isStarting || _conversations.value.isEmpty()) {
                        _isConversationsLoading.value = true
                    } else {
                        _isConversationsLoading.value = false
                    }
                    delay(20_000) // Auto-retry conversation sync every 20 seconds while offline
                }
            }
        }
    }

    /**
     * Retries all connections: both sidebar conversation list and active chat stream
     */
    override fun retryConnections() {
        _conversationError.value = null
        val conv = _currentConversation.value
        val isExistingConv = conv != null && conv.title != "New Chat" && _conversations.value.any { it.id == conv.id }
        if (_messages.value.isEmpty() && isExistingConv) {
            _isLoadingConversation.value = true
        }
        _isReconnecting.value = true
        syncAgyConversations(force = true)
        val convId = conv?.id
        if (!convId.isNullOrBlank() && isExistingConv) {
            startPersistentStream(convId)
        }
        refreshQuotas()
        checkBridgeHealth()
        checkAgyAuthStatus()
        backendScope.launch {
            ai.antigem.data.daemon.IdeDaemonManager.checkHealthAndReconnect(isSilent = false)
        }
    }

    /**
     * Called when the app comes into focus / foreground.
     * Checks both RPC streams and reconnects if dropped.
     */
    override fun onAppForegrounded() {
        android.util.Log.d("ChatViewModel", "App foregrounded: inspecting RPC streams...")
        backendScope.launch {
            val conv = _currentConversation.value
            val isExistingConv = conv != null && conv.title != "New Chat" && _conversations.value.any { it.id == conv.id }
            val isSyncActive = syncJob?.isActive == true
            val isStreamActive = persistentStreamJob?.isActive == true

            if (!isSyncActive || _isServerOnline.value != true) {
                syncAgyConversations(force = true)
            }
            if (conv != null && isExistingConv && (!isStreamActive || _isServerOnline.value != true)) {
                startPersistentStream(conv.id)
            }
            refreshQuotas()
            if (!_agyAuthInfo.value.isLoggedIn || _agyAuthInfo.value.status == ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING) {
                checkAgyAuthStatus(userInitiated = false)
            }
            ai.antigem.data.daemon.IdeDaemonManager.checkHealthAndReconnect(isSilent = true)
        }
    }

    fun canChangeWorkspace(conversationId: String): Boolean =
        conversationId.isBlank() || (!knownDaemonCascadeIds.contains(conversationId) && _messages.value.isEmpty())

    fun onProjectChanged(projectPath: String) {
        _bridgeStatusMessage.value = null
        val conv = _currentConversation.value
        if (conv != null && canChangeWorkspace(conv.id)) {
            val uri = ai.antigem.data.agent.appWorkspaceUri(application, projectPath)
            _currentConversation.value = conv.copy(workspaceUri = uri)
        }
        if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) return
        backendScope.launch {
            val httpUrl = AuthPreferences.currentBridgeHttpUrl
            val model = _selectedModelId.value.ifBlank { _availableModels.value.firstOrNull()?.id ?: "" }
            agyBridgeService.prewarm(
                conversationId = _currentConversation.value?.id,
                model = model,
                workspaceDir = projectPath,
                httpBaseUrl = httpUrl
            )
        }
    }

    override fun startNewChat() {
        if (_messages.value.isEmpty()) _currentConversation.value?.let { unstartedCascadeIds.remove(it.id) }
        ai.antigem.data.local.LocalServerManager.ensureAgyHubStarted(application)
        persistentStreamJob?.cancel()
        persistentStreamJob = null
        activeStreamConversationId = null
        currentAssistantMsgId = null
        currentTurnStartStep = 0
        totalStepsCount = 0
        isPromptInFlight = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        _isStreaming.value = false
        _bridgeStatusMessage.value = null
        clearOptimisticSend()
        _streamRun.value = null
        _queuedMessages.value = emptyList()
        // a new chat starts on the model the user last picked, not on the one an opened chat showed
        _availableModels.value.firstOrNull { it.id == pickedModelId || it.key == pickedModelId }
            ?.let { _selectedModelId.value = it.id }

        val modelToUse = if (_selectedModelId.value.isNotBlank()) {
            ai.antigem.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
        } else {
            (_enabledModels.value.firstOrNull()?.id ?: "")
        }
        val defaultProjPath = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path ?: ""
        val defaultWorkspaceUri = if (defaultProjPath.isNotBlank()) {
            if (defaultProjPath.startsWith("file://")) defaultProjPath else "file://$defaultProjPath"
        } else ""
        // a cloud project picked in the project chooser: the chat runs in Google's cloud (Remote Agents)
        val cloudProject = AgyCloud.selectedProjectId.value?.takeIf { AgyCloud.enabled.value }
        val newConv = Conversation(
            id = UUID.randomUUID().toString(),
            title = "New Chat",
            modelId = modelToUse,
            sessionId = UUID.randomUUID().toString(),
            workspaceUri = if (cloudProject != null) "" else defaultWorkspaceUri,
            cloudProjectId = cloudProject
        )
        unstartedCascadeIds.add(newConv.id)
        _currentConversation.value = newConv
        trajectoryEngine.reset(newConv.id, force = true)
        uiHooks.onChatFocusChanged(newConv.id)
        _messages.value = emptyList()
        _isLoadingConversation.value = false
        _conversationError.value = null
    }

    override fun selectConversation(id: String) {
        if (_messages.value.isEmpty()) _currentConversation.value?.takeIf { it.id != id }
            ?.let { unstartedCascadeIds.remove(it.id) }
        Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] id=$id, activeStreamId=$activeStreamConversationId, isLoading=${_isLoadingConversation.value}, msgCount=${_messages.value.size}")
        if (id == activeStreamConversationId && !_isLoadingConversation.value && _messages.value.isNotEmpty()) {
            Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] Skipped: already active conversation with messages")
            return
        }

        persistentStreamJob?.cancel()
        persistentStreamJob = null
        activeStreamConversationId = id
        currentAssistantMsgId = null
        currentTurnStartStep = 0
        totalStepsCount = 0
        isPromptInFlight = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        trajectoryEngine.reset(id, force = true)
        uiHooks.onChatFocusChanged(id)
        currentTrajectoryId = ""
        _isStreaming.value = false
        _bridgeStatusMessage.value = null
        _messages.value = emptyList()
        _isLoadingConversation.value = true
        clearOptimisticSend()
        _streamRun.value = null
        _queuedMessages.value = emptyList()

        backendScope.launch {
            _conversationError.value = null

            val conv = _conversations.value.find { it.id == id }
                ?: Conversation(id = id, title = "Antigravity Chat", sessionId = id)
            Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] Launching stream for conv: title='${conv.title}', id=${conv.id}")
            _currentConversation.value = conv
            // this app's pending queued sends for the chat (the daemon's queue arrives with the first frame)
            refreshQueuedMessages(id)
            _selectedModelId.value = chatModels[id] ?: conv.modelId.takeIf { it.isNotBlank() }
                ?: _availableModels.value.firstOrNull { it.id == pickedModelId || it.key == pickedModelId }?.id
                ?: _availableModels.value.firstOrNull { it.isDefault }?.id.orEmpty()
            // Reuse the recorded owner rather than the currently selected environment.
            if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                val owner = targetRuntime(conv)
                if (owner != null) {
                    val manager = ai.antigem.data.local.LocalServerManager
                    // A verified binding is already usable; do not queue behind startup or
                    // wait for the foreground environment when opening another runtime's history.
                    if (manager.currentAgyHubRpcBinding(owner) == null) {
                        manager.ensureAgyHubStarted(application, owner)?.join()
                        withTimeoutOrNull(45_000L) {
                            manager.agyHubStatuses.first { statuses ->
                                statuses[owner]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                            }
                        }
                    }
                }
            } else if (conv.isCloud) {
                ai.antigem.data.local.LocalServerManager.ensureAgyHubStarted(application)
            }
            if (activeStreamConversationId != id) return@launch
            // Selecting an ID alone is not evidence that the active Hub owns it.
            if (!localCascadeMatches(id, conv.isCloud)) {
                _conversationError.value = "AGY 会话所属环境尚未连接或无法确认。"
                _isLoadingConversation.value = false
                return@launch
            }

            knownDaemonCascadeIds.add(id)

            // Connect persistent stream for real-time live streaming.
            // StreamAgentStateUpdates delivers the complete history in Chunk 0!
            startPersistentStream(id)
        }
    }

    /**
     * The project chooser picked a cloud project ([projectId]) or a local one (null). New chats start there, and the
     * chat on screen moves there too while nothing was sent in it yet.
     */
    fun setNewChatCloudProject(projectId: String?) {
        AgyCloud.select(projectId)
        val conv = _currentConversation.value ?: return
        if (conv.agent != AgentKind.AGY || _messages.value.isNotEmpty() || conv.cloudProjectId == projectId) return
        if (knownDaemonCascadeIds.contains(conv.id)) {
            // nothing sent yet, but the chat already exists on the hub (e.g. a voice call started it) and a hub chat
            // can't move between the cloud and the hub's machine: a fresh chat starts in the picked place instead
            startNewChat()
            return
        }
        _currentConversation.value = conv.copy(cloudProjectId = projectId, workspaceUri = if (projectId != null) "" else conv.workspaceUri)
    }

    /** startCascade failed only because the hub already has a chat with that id. */
    private fun isAlreadyOnHub(err: String?): Boolean = err?.contains("already exists", ignoreCase = true) == true

    /** The `Model` number of the model picked for the chat on screen (0 = not known), for voice calls. */
    fun startPersistentStream(conversationId: String) {
        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] convId=$conversationId, current activeId=$activeStreamConversationId, jobActive=${persistentStreamJob?.isActive}")
        if (conversationId.isBlank()) return

        // Another agent's chat is on screen: never stream it from the AGY hub
        if (_currentConversation.value?.let {
            it.id == conversationId && (it.agent != AgentKind.AGY || it.acpProvider != null || it.paseo)
        } == true) return

        // Brand new unsaved conversation: do not fetch trajectory from backend
        val isNewUnsaved = (_currentConversation.value?.id == conversationId && _currentConversation.value?.title == "New Chat" && _messages.value.isEmpty()) && !_conversations.value.any { it.id == conversationId }
        if (isNewUnsaved) {
            Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Skipped: $conversationId is a brand new unsaved chat")
            _isLoadingConversation.value = false
            _conversationError.value = null
            return
        }

        val streamConversation = _currentConversation.value?.takeIf { it.id == conversationId }
            ?: _conversations.value.find { it.id == conversationId }
        if (!localCascadeMatches(conversationId, streamConversation?.isCloud == true)) {
            _isLoadingConversation.value = false
            _conversationError.value = "AGY 会话所属环境尚未连接或无法确认。"
            return
        }

        if (activeStreamConversationId == conversationId && persistentStreamJob?.isActive == true) {
            Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Already actively running for $conversationId")
            return
        }

        persistentStreamJob?.cancel()
        activeStreamConversationId = conversationId
        currentTurnStartStep = 0
        totalStepsCount = 0

        if (_messages.value.isEmpty()) {
            _isLoadingConversation.value = true
            _conversationError.value = null
        }

        persistentStreamJob = backendScope.launch(Dispatchers.IO) {
            val hubUrl = AuthPreferences.currentHubUrl
            var isFirstChunk = true
            val lastFrameAtMs = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
            var lastRehydrateAtMs = 0L

            if (trajectoryEngine.conversationId != conversationId || _messages.value.isEmpty()) {
                trajectoryEngine.reset(conversationId)
            }

            Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Starting loop for $conversationId on $hubUrl")

            while (activeStreamConversationId == conversationId) {
                var rehydrateRequested = false
                var streamFailure: Exception? = null
                try {
                    kotlinx.coroutines.coroutineScope {
                        val collectJob = launch {
                            try {
                                agyHubClient.streamAgentStateUpdates(conversationId, hubUrl).collect { resp ->
                                    if (activeStreamConversationId != conversationId) {
                                        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel Stream] Dropping frame for inactive conversation (active=$activeStreamConversationId vs frame=$conversationId)")
                                        return@collect
                                    }

                                    lastFrameAtMs.set(android.os.SystemClock.elapsedRealtime())

                                    val update = resp.update
                                    val statusStr = update?.status?.name ?: ""
                                    val stepsCount = update?.main_trajectory_update?.steps_update?.steps?.size ?: 0
                                    Log.d("CHAT_OPEN_DEBUG", "📥 [ChatViewModel Stream Frame] convId=$conversationId, isFirstChunk=$isFirstChunk, status=$statusStr, stepsCount=$stepsCount")
                                    val historyChunk = isFirstChunk
                                    isFirstChunk = false
                                    val turns = if (update != null) trajectoryEngine.ingestAgentStateUpdate(update) else trajectoryEngine.getTurns()
                                    val msgs = trajectoryEngine.toChatMessages(conversationId, turns)


                                    withContext(Dispatchers.Main) {
                                        if (activeStreamConversationId != conversationId) return@withContext
                                        _isServerOnline.value = true
                                        _conversationError.value = null
                                        _isLoadingConversation.value = false
                                        _isReconnecting.value = false

                                        val isRunning = trajectoryEngine.isRunning
                                        val isWaiting = trajectoryEngine.isWaitingInteraction
                                        _isStreaming.value = isRunning && !isWaiting
                                        _streamRun.value = StreamRunState(conversationId, isRunning, trajectoryEngine.fullyIdle)
                                        _optimisticSend.value?.let { o ->
                                            // the sent message started (loop running) or already finished (its step is there)
                                            if (o.conversationId == conversationId && (isRunning || trajectoryEngine.hasSeenClientTag(o.tag))) {
                                                clearOptimisticSend()
                                            }
                                        }
                                        refreshQueuedMessages(conversationId)

                                        Log.d("CHAT_OPEN_DEBUG", "✨ [ChatViewModel State Update] convId=$conversationId, turnsCount=${turns.size}, msgsCount=${msgs.size}, isRunning=$isRunning, isWaiting=$isWaiting")

                                        _messages.value = msgs
                                        reconcileSupplements(conversationId, msgs)
                                        if (historyChunk) adoptChatModelFromHistory(conversationId, msgs)
                                    }
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                streamFailure = e
                            }
                        }

                        val watchdogJob = launch {
                            var mismatchSinceMs = 0L
                            while (isActive && collectJob.isActive && activeStreamConversationId == conversationId) {
                                delay(1_000L)
                                val now = android.os.SystemClock.elapsedRealtime()
                                val streamRunning = _streamRun.value?.let { it.conversationId == conversationId && it.loopRunning } == true
                                val optimisticActive = _optimisticSend.value?.conversationId == conversationId
                                val summaryConv = _conversations.value.find { it.id == conversationId }
                                val summaryIdle = summaryConv != null && !summaryConv.isRunning
                                val silentMs = now - lastFrameAtMs.get()
                                if (streamRunning && !optimisticActive && summaryIdle && silentMs >= 5_000L) {
                                    if (mismatchSinceMs == 0L) mismatchSinceMs = now
                                    if (now - mismatchSinceMs >= 4_000L && now - lastRehydrateAtMs >= 10_000L) {
                                        Log.w("CHAT_OPEN_DEBUG", "🔄 [ChatViewModel Stream Watchdog] Stream RUNNING while summary IDLE and silent for ${silentMs}ms (convId=$conversationId); rehydrating")
                                        lastRehydrateAtMs = now
                                        rehydrateRequested = true
                                        collectJob.cancel()
                                        break
                                    }
                                } else {
                                    mismatchSinceMs = 0L
                                }
                            }
                        }

                        collectJob.join()
                        watchdogJob.cancel()
                    }

                    if (rehydrateRequested && activeStreamConversationId == conversationId) {
                        isFirstChunk = true
                        continue
                    }
                    streamFailure?.let { throw it }

                    if (isFirstChunk) {
                        if (activeStreamConversationId != conversationId) break
                        val isHubOnline = agyBridgeService.hubStatus.value.status == "online"
                        Log.w("CHAT_OPEN_DEBUG", "⚠️ [ChatViewModel Stream Loop] Stream finished without delivering frames: isFirstChunk=true, isHubOnline=$isHubOnline")
                        withContext(Dispatchers.Main) {
                            _isLoadingConversation.value = false
                            _isReconnecting.value = false
                            val isKnownExisting = _conversations.value.any { it.id == conversationId && it.title != "New Chat" }
                            if (activeStreamConversationId == conversationId) {
                                if (isKnownExisting && _messages.value.isEmpty()) {
                                    _conversationError.value = "未收到 Antigravity 的任何消息。点按“重试”。"
                                    _isServerOnline.value = isHubOnline
                                } else {
                                    _conversationError.value = null
                                }
                            }
                        }
                        break
                    } else {
                        // Normal disconnection after receiving data; clean up in-flight states and stop loop so banner stays stable
                        withContext(Dispatchers.Main) {
                            _isServerOnline.value = false
                            _isReconnecting.value = false
                            if (isPromptInFlight || _isStreaming.value) {
                                isPromptInFlight = false
                                _isStreaming.value = false
                                trajectoryEngine.cancelRunning()
                                markLastAssistantMessageDisconnected()
                            }
                        }
                        break
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) {
                        break
                    }
                    Log.e("CHAT_OPEN_DEBUG", "❌ [ChatViewModel Stream Exception] convId=$conversationId: ${e.message}", e)
                    Log.w("ChatViewModel", "Persistent stream error ($conversationId): ${e.message}")
                    val rawErr = e.localizedMessage ?: e.message ?: e.toString()
                    val helpfulMsg = if (rawErr.contains("Connect", ignoreCase = true) || rawErr.contains("Failed to connect", ignoreCase = true)) {
                        "Cannot connect to Antigravity. Make sure Antigravity is running and tap Retry."
                    } else {
                        "Error loading conversation: $rawErr"
                    }

                    withContext(Dispatchers.Main) {
                        _isServerOnline.value = false
                        _isReconnecting.value = false
                        _isLoadingConversation.value = false
                        if (_messages.value.isEmpty()) {
                            _conversationError.value = helpfulMsg
                        }
                        if (isPromptInFlight || _isStreaming.value) {
                            isPromptInFlight = false
                            _isStreaming.value = false
                            trajectoryEngine.cancelRunning()
                            markLastAssistantMessageDisconnected()
                        }
                    }
                    break
                }
            }
            // no live stream for this chat any more: its sidebar summary decides again
            _streamRun.compareAndSet(_streamRun.value?.takeIf { it.conversationId == conversationId }, null)
        }
    }

    private fun clearOptimisticSend() {
        optimisticTimeoutJob?.cancel()
        optimisticTimeoutJob = null
        _optimisticSend.value = null
    }

    private fun startOptimisticSend(conversationId: String, tag: String) {
        optimisticTimeoutJob?.cancel()
        _optimisticSend.value = OptimisticSend(conversationId, tag)
        // safety net only: the stream normally confirms within a moment
        optimisticTimeoutJob = backendScope.launch {
            delay(30_000)
            if (_optimisticSend.value?.tag == tag) _optimisticSend.value = null
        }
    }

    /** The open chat's queue: the daemon's queued messages plus sends from this app it does not list yet. */
    private fun refreshQueuedMessages(conversationId: String) {
        if (_currentConversation.value?.id != conversationId) return
        val server = if (trajectoryEngine.conversationId == conversationId) trajectoryEngine.queuedMessages() else emptyList()
        val origin = conversationQueueOrigin(conversationId)
        val serverTags = server.flatMap { it.tags }.toSet()
        val local = localQueued[conversationId]
        val pending = if (local == null) emptyList() else synchronized(local) {
            // listed by the daemon now (or already delivered): no longer pending here
            local.keys.removeAll { it in serverTags || trajectoryEngine.hasSeenClientTag(it) }
            local.values.toList()
        }
        _queuedMessages.value = server.map { e ->
            val key = QueueKey(origin, conversationId, e.id)
            val operating = key in queueActions
            ai.antigem.domain.model.QueuedMessage(
                id = e.id,
                text = e.text,
                attachmentCount = e.media.size,
                canSendNow = !operating && key !in promotedOrUncertain &&
                    e.deliveryStrategy == exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE,
                canDelete = !operating,
                isPending = operating
            )
        } + pending
    }

    private fun markLastAssistantMessageDisconnected() {
        val list = _messages.value.toMutableList()
        var updated = false
        for (i in list.indices.reversed()) {
            val msg = list[i]
            if (msg.role == MessageRole.ASSISTANT && msg.isStreaming) {
                val newContent = if (msg.content.isBlank() && msg.toolCalls.isEmpty()) {
                    ChatErrorPresentation(
                        title = "Connection interrupted",
                        userMessage = "Connection to Antigravity daemon was interrupted."
                    ).marker()
                } else {
                    msg.content
                }
                list[i] = msg.copy(content = newContent, isStreaming = false)
                updated = true
            }
        }
        if (updated) {
            _messages.value = list
        }
    }

    private fun pinCascadeAction(id: String): AgyHubPinnedOperation? {
        val conv = _currentConversation.value?.takeIf { it.id == id }
            ?: _conversations.value.find { it.id == id }
        return try {
            check(localCascadeMatches(id, conv?.isCloud == true)) { "AGY 会话所属环境尚未连接或无法确认。" }
            AgyHubPinnedOperation.capture(conv?.let(::targetRuntime))
        } catch (failure: Exception) {
            uiHooks.onErrorMessage(failure.message ?: "AGY 会话连接不可用。")
            null
        }
    }

    override fun deleteConversation(id: String) {
        val pinned = pinCascadeAction(id) ?: return
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        backendScope.launch(pinned) {
            val hubUrl = AuthPreferences.currentHubUrl
            val deleted = agyHubClient.deleteCascadeTrajectory(id, hubUrl)
            if (deleted.getOrNull() != true) {
                uiHooks.onErrorMessage("无法删除：${deleted.exceptionOrNull()?.message ?: "Hub 未确认删除"}")
                return@launch
            }
            _conversations.value = _conversations.value.filter { it.id != id }
            knownDaemonCascadeIds.remove(id)
            unstartedCascadeIds.remove(id)
            ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
            if (_currentConversation.value?.id == id) {
                val remaining = _conversations.value
                if (remaining.isNotEmpty()) {
                    selectConversation(remaining.first().id)
                } else {
                    startNewChat()
                }
            }
        }
    }

    /** Renames a chat: the daemon stores the title in its annotations and the summaries stream pushes it back. */
    override fun renameConversation(id: String, title: String) {
        val clean = title.trim().ifBlank { return }
        val pinned = pinCascadeAction(id) ?: return
        val oldTitle = _conversations.value.find { it.id == id }?.title
        _conversations.updateConversationRow(id) { it.copy(title = clean) }
        _currentConversation.updateFocusedConversation(id) { it.copy(title = clean) }
        backendScope.launch(pinned) {
            agyHubClient.updateConversationTitle(id, clean, AuthPreferences.currentHubUrl).onFailure { e ->
                Log.w("AgyChatBackend", "rename failed: ${e.message}")
                if (oldTitle != null) {
                    _conversations.updateConversationRow(id) { if (it.title == clean) it.copy(title = oldTitle) else it }
                    _currentConversation.updateFocusedConversation(id) { if (it.title == clean) it.copy(title = oldTitle) else it }
                }
                uiHooks.onErrorMessage("无法重命名：${e.message}")
            }
        }
    }

    /** Archives / unarchives a chat: the daemon stores it in the chat's annotations and the summaries stream pushes it back. */
    override fun setArchived(id: String, archived: Boolean) {
        val before = _conversations.value.find { it.id == id }?.archived ?: return
        if (before == archived) return
        val pinned = pinCascadeAction(id) ?: return
        _conversations.updateConversationRow(id) { it.copy(archived = archived) }
        _currentConversation.updateFocusedConversation(id) { it.copy(archived = archived) }
        backendScope.launch(pinned) {
            agyHubClient.setConversationArchived(id, archived, AuthPreferences.currentHubUrl).onFailure { e ->
                Log.w("AgyChatBackend", "archive failed: ${e.message}")
                _conversations.updateConversationRow(id) { it.copy(archived = before) }
                _currentConversation.updateFocusedConversation(id) { it.copy(archived = before) }
                uiHooks.onErrorMessage("Could not ${if (archived) "archive" else "unarchive"}: ${e.message}")
            }
        }
    }

    override fun forkConversation(id: String) {
        val pinned = pinCascadeAction(id) ?: return
        val source = _conversations.value.find { it.id == id }
            ?: _currentConversation.value?.takeIf { it.id == id }
        backendScope.launch(pinned) {
            _isLoadingConversation.value = true
            _conversationError.value = null
            try {
                val hubUrl = AuthPreferences.currentHubUrl
                val res = agyHubClient.forkConversation(sourceCascadeId = id, forkAtStepIndex = null, hubUrl = hubUrl)
                if (res.isSuccess) {
                    val newCascadeId = res.getOrThrow()
                    if (newCascadeId.isNotBlank()) {
                        pinned.verify()
                        if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() && source?.isCloud != true)
                            check(rememberCascadeOwner(newCascadeId, pinned.runtimeId)) { "无法确认分叉会话所属环境。" }
                        selectConversation(newCascadeId)
                    }
                } else {
                    _conversationError.value = "分叉失败：${res.exceptionOrNull()?.message}"
                }
            } catch (e: Exception) {
                android.util.Log.e("ChatViewModel", "Fork failed: ${e.message}")
                _conversationError.value = "分叉出错：${e.message}"
            } finally {
                _isLoadingConversation.value = false
            }
        }
    }

    /** The model each chat was last given (the picker shows it when the chat is opened). */
    private val chatModels = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun rememberChatModel(chatId: String, modelId: String) {
        if (chatId.isBlank() || modelId.isBlank()) return
        chatModels[chatId] = modelId
        if (_currentConversation.value?.id == chatId) _selectedModelId.value = modelId
    }

    /**
     * On opening a chat whose model was not picked in this session, the picker shows the model of its last reply
     * (as Claude / OpenCode chats do). Only for this chat: the saved default model is left as it is.
     */
    private fun adoptChatModelFromHistory(chatId: String, msgs: List<ChatMessage>) {
        if (chatModels.containsKey(chatId)) return
        val lastModel = msgs.lastOrNull { it.role == MessageRole.ASSISTANT && !it.modelId.isNullOrBlank() }?.modelId ?: return
        val model = _availableModels.value.firstOrNull { it.id == lastModel || it.key == lastModel } ?: return
        rememberChatModel(chatId, model.id)
    }

    /** The model a message to [chatId] should use: the one set for that chat, else the picker's. */
    fun modelOfChat(chatId: String): String = chatModels[chatId] ?: _selectedModelId.value

    override fun selectModel(modelId: String) {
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


    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean {
        if (content.isBlank() && _attachments.value.isEmpty()) return false
        if (!AuthPreferences.currentRemoteMode && ai.antigem.data.remote.AgyAccounts.versionChanging) {
            android.widget.Toast.makeText(application, "AGY 正在切换版本，请稍后再试", android.widget.Toast.LENGTH_SHORT).show()
            return false
        }

        val conv = _currentConversation.value ?: return false
        val target = targetRuntime(conv)
        val state = systemConnectionState.value
        val localRpc = target?.let { ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding(it) }
        if (if (target != null) localRpc?.loggedIn != true else !state.canSend) {
            val reason = when (state.status) {
                ai.antigem.data.remote.SystemStatus.OFFLINE -> R.string.native_agy_toast_server_offline
                ai.antigem.data.remote.SystemStatus.STARTING -> R.string.native_agy_toast_server_starting
                ai.antigem.data.remote.SystemStatus.ACQUIRING_CSRF -> R.string.native_agy_toast_security_token
                ai.antigem.data.remote.SystemStatus.CHECKING_AUTH -> R.string.native_agy_toast_verifying_authentication
                ai.antigem.data.remote.SystemStatus.UNAUTHENTICATED -> R.string.native_agy_toast_sign_in_to_send
                ai.antigem.data.remote.SystemStatus.ERROR -> R.string.native_agy_toast_send_server_error
                else -> R.string.native_agy_toast_cannot_send_message
            }
            android.widget.Toast.makeText(application, reason, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }

        val pinned = try {
            checkCascadeOwner(conv, newAllowed = conv.id in unstartedCascadeIds && conv.id !in knownDaemonCascadeIds, runtimeId = target)
            AgyHubPinnedOperation.capture(target)
        } catch (failure: Exception) {
            android.widget.Toast.makeText(application, failure.message ?: "AGY 会话连接不可用。",
                android.widget.Toast.LENGTH_LONG).show()
            return false
        }

        val currentAtts = _attachments.value
        val inlineText = currentAtts.mapNotNull { attachment ->
            ai.antigem.data.files.AttachedFiles.decodeInlineText(attachment)?.let {
                attachment.id to "Attached file: ${attachment.name}\n$it"
            }
        }.toMap()
        val finalPrompt = content.trim().ifBlank {
            if (currentAtts.any { it.isAudio }) "Voice note" else if (currentAtts.any { it.isImage }) "Image" else "Attachment"
        }
        _attachments.value = emptyList()

        val userMsg = ChatMessage(
            conversationId = conv.id,
            role = MessageRole.USER,
            content = finalPrompt,
            attachments = currentAtts
        )

        var updatedConv = conv
        val isFirstUserMsg = _messages.value.none { it.role == MessageRole.USER }
        val isGenericTitle = updatedConv.title == "New Chat" || updatedConv.title == "Antigravity Chat" || updatedConv.title.isBlank()
        if (isGenericTitle || isFirstUserMsg) {
            val firstLine = ai.antigem.data.remote.PromptExpansion.collapse(finalPrompt).trim().lines().firstOrNull { it.isNotBlank() } ?: "Chat"
            val cleanTitle = firstLine.take(40) + if (firstLine.length > 40) "..." else ""
            updatedConv = updatedConv.copy(title = cleanTitle)
        }

        updatedConv = updatedConv.copy(updatedAt = System.currentTimeMillis(), modelId = _selectedModelId.value)
        _currentConversation.value = updatedConv

        // Like the hub web UI: a fully idle chat runs the message now; otherwise it is queued and the daemon sends it
        // when the agent is done (it was always WHEN_IDLE before, so a message sent while the chat was "idle" with
        // background work vanished until then)
        val queued = isCurrentChatActivelyRunning.value || isCurrentChatBackgroundActive.value
        val clientMessageId = UUID.randomUUID().toString()
        val clientTag = ai.antigem.data.remote.services.AgyChatService.clientMsgTag(clientMessageId)
        val updatedList: List<ChatMessage>
        if (queued) {
            val entries = localQueued.getOrPut(conv.id) { LinkedHashMap() }
            synchronized(entries) {
                entries[clientTag] = ai.antigem.domain.model.QueuedMessage(
                    id = clientTag,
                    text = finalPrompt,
                    attachmentCount = currentAtts.size,
                    canSendNow = false,
                    canDelete = false,
                    isPending = true
                )
            }
            refreshQueuedMessages(conv.id)
            updatedList = _messages.value
        } else {
            startOptimisticSend(conv.id, clientTag)
            trajectoryEngine.submitUserPrompt(finalPrompt, currentAtts, conv.id)
            updatedList = trajectoryEngine.toChatMessages(conv.id)
            _messages.value = updatedList
        }

        backendScope.launch(pinned) {
            _conversations.update { mergeAgentConversations(listOf(updatedConv), it) }

            // Prepare media payload for all attachments (images, audio, files)
            val mediaList = mutableListOf<ai.antigem.data.remote.AgyHubClient.AgyMediaItem>()
            val hubUrl = AuthPreferences.currentHubUrl

            for (att in currentAtts) {
                if (att.id in inlineText) continue
                // A file by path is already listed in the message's text. Its own path is never sent as Media.uri:
                // the hub MOVES a file given that way, so only an image's shrunk copy goes (saved as a hub artifact)
                if (att.reference && att.base64.isNullOrBlank()) continue
                var hostPath = if (!att.reference && att.path.isNotBlank() && !att.path.startsWith("/data/") && !att.path.startsWith("content://")) att.path else ""
                val b64 = when {
                    !att.base64.isNullOrBlank() -> att.base64
                    att.path.isNotBlank() && java.io.File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(application, att.path)).exists() -> {
                        android.util.Base64.encodeToString(java.io.File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(application, att.path)).readBytes(), android.util.Base64.NO_WRAP)
                    }
                    !att.localUri.isNullOrBlank() && java.io.File(android.net.Uri.parse(att.localUri).path ?: "").exists() -> {
                        android.util.Base64.encodeToString(java.io.File(android.net.Uri.parse(att.localUri).path ?: "").readBytes(), android.util.Base64.NO_WRAP)
                    }
                    else -> null
                }

                val ext = (att.name.ifBlank { hostPath }).substringAfterLast('.', "").lowercase()
                val resolvedMime: String = att.mimeType?.takeIf { it.isNotBlank() } ?: when {
                    att.isAudio -> "audio/mp4"
                    att.isImage -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/jpeg"
                    else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                }

                if (hostPath.isBlank() && !b64.isNullOrBlank()) {
                    try {
                        val saveRes = agyHubClient.saveMediaAsArtifact(
                            mimeType = resolvedMime,
                            base64Data = b64,
                            description = att.name,
                            thumbnailBase64 = if (att.isImage) b64 else "",
                            hubUrl = hubUrl
                        )
                        if (saveRes.isSuccess) {
                            hostPath = saveRes.getOrThrow()
                        }
                    } catch (e: Exception) {
                        Log.w("ChatViewModel", "SaveMediaAsArtifact failed: ${e.message}")
                    }
                }

                val isImageOrAudio = resolvedMime.startsWith("image/") || resolvedMime.startsWith("audio/")
                if (!b64.isNullOrBlank() || hostPath.isNotBlank()) {
                    mediaList.add(
                        ai.antigem.data.remote.AgyHubClient.AgyMediaItem(
                            mimeType = resolvedMime,
                            base64 = if (isImageOrAudio) (b64 ?: "") else "",
                            durationSeconds = att.durationSeconds,
                            description = att.name.ifBlank { if (att.isAudio) "Voice note" else if (att.isImage) "Image" else "Attachment" },
                            uri = if (hostPath.isNotBlank()) hostPath else null,
                            thumbnail = if (att.isImage) b64 else null
                        )
                    )
                }
            }

            ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "agy", clientMessageId, currentAtts)
            executeStream(
                updatedConv, updatedList,
                mediaItems = mediaList,
                promptText = (listOf(finalPrompt) + inlineText.values).joinToString("\n\n"),
                queued = queued,
                clientMessageId = clientMessageId,
                onAccepted = onAccepted,
                pinnedOperation = pinned,
                onNotSent = onNotSent
            )
        }
        return true
    }

    /**
     * Legacy single-entry promotion is a send followed by delete, NOT an atomic
     * native reprioritize operation. Never retry an ambiguous send or hide the
     * original entry if the following delete fails.
     * NEXT_INVOCATION is step-boundary steering, not interruption.
     */
    fun sendQueuedNow(id: String) {
        val conv = _currentConversation.value ?: return
        val selectedModelId = _selectedModelId.value
        if (trajectoryEngine.conversationId != conv.id) return
        val entry = trajectoryEngine.queuedMessages().singleOrNull { it.id == id } ?: return
        if (entry.deliveryStrategy != exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE) return
        val pinned = pinCascadeAction(conv.id) ?: return
        val origin = conversationQueueOrigin(conv.id)
        val key = QueueKey(origin, conv.id, id)
        if (key in promotedOrUncertain || !queueActions.add(key)) return
        if (promotedOrUncertain.size >= 512 || pendingSupplements.value.size >= 512) {
            queueActions.remove(key)
            return
        }
        val clientMessageId = UUID.randomUUID().toString()
        val tag = ai.antigem.data.remote.services.AgyChatService.clientMsgTag(clientMessageId)
        pendingSupplements.update { it + (key to ChatMessage(
            id = "agy_supplement_$clientMessageId",
            conversationId = conv.id,
            role = MessageRole.USER,
            content = entry.text,
            checkpointKey = clientMessageId,
            isSupplement = true,
            supplementDelivery = ai.antigem.domain.model.SupplementDelivery.SENDING
        )) }
        refreshQueuedMessages(conv.id)
        backendScope.launch(Dispatchers.IO + pinned) {
            var notice: String? = null
            var accepted = false
            try {
                val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(selectedModelId)
                val policy = securityManager.commandPolicy(conv)
                check(conversationQueueOrigin(conv.id) == origin && _currentConversation.value?.id == conv.id &&
                    trajectoryEngine.conversationId == conv.id &&
                    trajectoryEngine.queuedMessages().singleOrNull { it.id == id } == entry) { "队列已变化" }
                promotedOrUncertain.add(key)
                withContext(Dispatchers.Main) {
                    startOptimisticSend(conv.id, tag)
                }
                agyHubClient.sendUserPrompt(
                    cascadeId = conv.id, text = entry.text, modelEnum = modelEnum,
                    autoExecutionPolicy = policy,
                    hubUrl = origin.hub,
                    deliveryStrategy = exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION,
                    clientMessageId = clientMessageId, rawMedia = entry.media, cloud = conv.isCloud,
                    isSupplement = true
                ).getOrThrow()
                accepted = true
                updateSupplementDelivery(key, ai.antigem.domain.model.SupplementDelivery.WAITING_FOR_AGENT)
                if (conversationQueueOrigin(conv.id) != origin) {
                    notice = "发送已获确认，但账户或连接已变化；未删除旧队列项。"
                } else {
                    val deleted = agyHubClient.deleteAgentMessage(conv.id, id, origin.hub)
                    if (deleted.isFailure) notice = "新消息已提交，但原队列项删除未获确认；请核对，勿重复发送。"
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                notice = if (key in promotedOrUncertain) "插入结果未获确认，原队列保留，请核对后处理。"
                    else "队列或连接已变化，未执行插入。"
            } finally {
                queueActions.remove(key)
                if (!accepted) {
                    if (key in promotedOrUncertain) {
                        updateSupplementDelivery(key, ai.antigem.domain.model.SupplementDelivery.UNCONFIRMED)
                    } else pendingSupplements.update { it - key }
                }
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    if (_optimisticSend.value?.tag == tag && notice != null) clearOptimisticSend()
                    refreshQueuedMessages(conv.id)
                    notice?.let { android.widget.Toast.makeText(application, it, android.widget.Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun updateSupplementDelivery(key: QueueKey, delivery: ai.antigem.domain.model.SupplementDelivery) {
        pendingSupplements.update { drafts ->
            val draft = drafts[key] ?: return@update drafts
            drafts + (key to draft.copy(supplementDelivery = delivery))
        }
    }

    private fun reconcileSupplements(conversationId: String, native: List<ChatMessage>) {
        if (pendingSupplements.value.isEmpty()) return
        val origin = conversationQueueOrigin(conversationId)
        val receipts = native.asSequence()
            .filter { it.conversationId == conversationId && it.role == MessageRole.USER }
            .mapNotNull { it.checkpointKey }.toHashSet()
        if (receipts.isEmpty()) return
        pendingSupplements.update { drafts ->
            drafts.filterNot { (key, draft) ->
                key.conversation == conversationId && key.origin == origin && draft.checkpointKey in receipts
            }
        }
    }

    /** Native deletion; leave the row visible until a real queue update removes it. */
    fun deleteQueued(id: String) {
        val conv = _currentConversation.value ?: return
        if (trajectoryEngine.conversationId != conv.id ||
            trajectoryEngine.queuedMessages().count { it.id == id } != 1) return
        val pinned = pinCascadeAction(conv.id) ?: return
        val origin = conversationQueueOrigin(conv.id)
        val key = QueueKey(origin, conv.id, id)
        if (!queueActions.add(key)) return
        refreshQueuedMessages(conv.id)
        backendScope.launch(Dispatchers.IO + pinned) {
            var notice: String? = null
            try {
                check(conversationQueueOrigin(conv.id) == origin && _currentConversation.value?.id == conv.id)
                agyHubClient.deleteAgentMessage(conv.id, id, origin.hub).getOrThrow()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { notice = "队列删除未获确认，请等待原生状态更新。" }
            finally {
                queueActions.remove(key)
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    refreshQueuedMessages(conv.id)
                    notice?.let { android.widget.Toast.makeText(application, it, android.widget.Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    fun retryMessage(messageId: String) {
        if (_isStreaming.value) return
        val conv = _currentConversation.value?.copy(modelId = _selectedModelId.value) ?: return
        val current = _messages.value
        val index = current.indexOfFirst { it.id == messageId }
        if (index < 0) return

        val targetMsg = current[index]
        if (targetMsg.role == MessageRole.USER) {
            // Truncate following assistant responses and re-stream
            val truncated = current.take(index + 1)
            _messages.value = truncated
            backendScope.launch {
                executeStream(conv, truncated)
            }
        } else {
            // Assistant response retry: truncate this response and re-execute
            val truncated = current.take(index)
            _messages.value = truncated
            backendScope.launch {
                executeStream(conv, truncated)
            }
        }
    }

    fun prepareEditMessage(messageId: String): String? {
        val conv = _currentConversation.value ?: return null
        val current = _messages.value
        val index = current.indexOfFirst { it.id == messageId }
        if (index < 0) return null

        val targetMsg = current[index]
        val truncated = current.take(index)
        _messages.value = truncated
        return targetMsg.content
    }

    /** Restore the input only after the owning Hub confirms the native rewind. */
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
        val conv = _currentConversation.value?.takeIf { it.id == targetMsg.conversationId } ?: return
        val current = _messages.value
        val index = current.indexOfFirst { it.id == targetMsg.id && it.role == MessageRole.USER }
        if (index < 0) return
        val step = targetMsg.stepIndex ?: run {
            uiHooks.onErrorMessage("无法确认要回退的原生用户消息。")
            return
        }
        val pinned = pinCascadeAction(conv.id) ?: return
        val origin = conversationQueueOrigin(conv.id)
        val model = modelOfChat(conv.id)
        val imageRegex = Regex("""\[Attached Image:\s*([^\]]+)\]\([^\)]+\)""", RegexOption.IGNORE_CASE)
        val fileRegex = Regex("""\[Attached File:\s*([^\]]+)\]\([^\)]+\)""", RegexOption.IGNORE_CASE)
        var cleanText = targetMsg.content
            .replace(imageRegex, "")
            .replace(fileRegex, "")
            .trim()
        if (cleanText == "Voice note" || cleanText == "Voice message") {
            cleanText = ""
        }

        backendScope.launch(pinned) {
            if (conversationQueueOrigin(conv.id) != origin || _currentConversation.value?.id != conv.id) {
                uiHooks.onErrorMessage("会话或连接已变化，未执行回退。")
                return@launch
            }
            val result = agyHubClient.revertUserMessage(conv.id,
                ai.antigem.data.remote.AgyHubClient.resolveModelEnum(model), step, origin.hub)
            result.onSuccess { targetStep ->
                if (targetStep < 0) {
                    _conversations.value = _conversations.value.filter { it.id != conv.id }
                    knownDaemonCascadeIds.remove(conv.id)
                }
                if (_currentConversation.value?.id != conv.id || conversationQueueOrigin(conv.id) != origin) return@onSuccess
                persistentStreamJob?.cancel()
                persistentStreamJob = null
                activeStreamConversationId = null
                _isStreaming.value = false
                isPromptInFlight = false
                _messages.value = current.take(index)
                if (targetMsg.attachments.isNotEmpty()) _attachments.value = targetMsg.attachments
                onRestored(cleanText)
                if (targetStep < 0) {
                    val draft = Conversation(
                        id = UUID.randomUUID().toString(),
                        title = "New Chat",
                        modelId = model,
                        sessionId = UUID.randomUUID().toString(),
                        workspaceUri = conv.workspaceUri,
                        cloudProjectId = conv.cloudProjectId
                    )
                    unstartedCascadeIds.add(draft.id)
                    _currentConversation.value = draft
                    trajectoryEngine.reset(draft.id, force = true)
                    uiHooks.onChatFocusChanged(draft.id)
                } else startPersistentStream(conv.id)
            }.onFailure {
                uiHooks.onErrorMessage("回退未获确认：${it.message}")
            }
        }
    }

    private suspend fun executeStream(
        conv: Conversation, 
        currentHistory: List<ChatMessage>,
        isRetryAfterRefresh: Boolean = false,
        existingAssistantMsgId: String? = null,
        existingToolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
        priorTextPrefix: String = "",
        mediaItems: List<ai.antigem.data.remote.AgyHubClient.AgyMediaItem> = emptyList(),
        // the text to send; null = the last user message of [currentHistory]
        promptText: String? = null,
        // queued for after the current work: no reply placeholder, it shows in the queued-messages card
        queued: Boolean = false,
        clientMessageId: String? = null,
        onAccepted: ((String) -> Unit)? = null,
        pinnedOperation: AgyHubPinnedOperation? = null,
        onNotSent: ((String) -> Unit)? = null
    ) {
        val pinned = try {
            pinnedOperation ?: AgyHubPinnedOperation.capture(targetRuntime(conv))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (_currentConversation.value?.id == conv.id) _conversationError.value = failure.message
            onNotSent?.invoke(conv.id)
            return
        }
        _bridgeStatusMessage.value = null

        val assistantMsgId = if (queued) (currentAssistantMsgId ?: "") else existingAssistantMsgId ?: UUID.randomUUID().toString()
        if (!queued) currentAssistantMsgId = assistantMsgId
        val clientTag = clientMessageId?.let { ai.antigem.data.remote.services.AgyChatService.clientMsgTag(it) }

        // a queued message that could not be sent: out of the queue card, and say so
        suspend fun failQueued(err: String) = withContext(Dispatchers.Main) {
            localQueued[conv.id]?.let { synchronized(it) { it.remove(clientTag) } }
            refreshQueuedMessages(conv.id)
            android.widget.Toast.makeText(application, application.getString(R.string.native_agy_toast_queue_failed, err), android.widget.Toast.LENGTH_SHORT).show()
        }

        if (queued) {
            // nothing to show in the chat yet
        } else if (existingAssistantMsgId == null) {
            val hasStreamingAssistant = _messages.value.any { it.role == MessageRole.ASSISTANT && it.isStreaming }
            if (!hasStreamingAssistant) {
                val assistantMsg = ChatMessage(
                    id = assistantMsgId,
                    conversationId = conv.id,
                    role = MessageRole.ASSISTANT,
                    content = priorTextPrefix,
                    toolCalls = existingToolCalls,
                    isStreaming = true
                )
                _messages.value = _messages.value + assistantMsg
            }
        } else {
            updateAssistantMessage(
                msgId = assistantMsgId,
                content = priorTextPrefix,
                thought = "",
                thoughtDuration = null,
                toolCalls = existingToolCalls,
                isStreaming = true,
                forceImmediate = true
            )
        }

        val hubUrl = AuthPreferences.currentHubUrl
        val userPrompt = promptText ?: currentHistory.lastOrNull { it.role == MessageRole.USER }?.content ?: ""
        val deliveryStrategy = if (queued) exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE
            else exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION
        val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(conv.modelId)

        val convWorkspace = conv.workspaceUri

        val isKnownOnDaemon = knownDaemonCascadeIds.contains(conv.id) ||
                (conv.id !in unstartedCascadeIds && conv.stepCount > 0)

        backendScope.launch(Dispatchers.IO + pinned) {
            var deliveryAttempted = false
            try {
                pinned.verify()
                checkCascadeOwner(conv, newAllowed = !isKnownOnDaemon && conv.id in unstartedCascadeIds && pinnedOperation != null, runtimeId = pinned.runtimeId)
                val workspaceUri = if (isKnownOnDaemon || convWorkspace.isBlank() || conv.isCloud) "" else {
                    val path = convWorkspace.removePrefix("file://")
                    val runtime = pinned.runtimeId?.let {
                        ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
                    }
                    val mapped = if (runtime == null) path else
                        ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, runtime, path)
                    "file://$mapped"
                }
                // If brand new conversation not yet on daemon, call startCascade FIRST and await it!
                if (!isKnownOnDaemon) {
                    val startRes = agyHubClient.startCascade(
                        cascadeId = conv.id,
                        modelEnum = modelEnum,
                        workspaceUri = workspaceUri,
                        hubUrl = hubUrl,
                        cloudProjectId = conv.cloudProjectId
                    )
                    // already on the hub (e.g. a voice call started it): nothing to start, carry on and send
                    if (startRes.isFailure && !isAlreadyOnHub(startRes.exceptionOrNull()?.message)) {
                        val rawErr = startRes.exceptionOrNull()?.message ?: "Failed to start conversation on daemon"
                        val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                        Log.e("ChatViewModel", "startCascade error: $rawErr")
                        // No prompt RPC has been made, even if cascade creation itself is uncertain.
                        onNotSent?.invoke(conv.id)
                        val formattedErr = ChatErrorPresentation(
                            title = if (conv.isCloud) "The cloud agent couldn't start"
                                else if (err.contains("auth", ignoreCase = true)) "Authentication Required" else "Failed to Start Conversation",
                            userMessage = err
                        ).marker()
                        if (queued) {
                            failQueued(err)
                            return@launch
                        }
                        withContext(Dispatchers.Main) {
                            clearOptimisticSend()
                            isPromptInFlight = false
                            _isStreaming.value = false
                            hasSeenTurnActivity = false
                            trajectoryEngine.cancelRunning()
                            updateAssistantMessage(
                                msgId = assistantMsgId,
                                content = formattedErr,
                                isStreaming = false,
                                forceImmediate = true
                            )
                        }
                        return@launch
                    }
                    if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                        pinned.verify()
                        check(rememberCascadeOwner(conv.id, pinned.runtimeId)) { "无法确认新 AGY 会话所属环境。" }
                    }
                    knownDaemonCascadeIds.add(conv.id)
                    unstartedCascadeIds.remove(conv.id)
                    if (workspaceUri.isNotBlank()) {
                        val projName = java.io.File(workspaceUri.removePrefix("file://")).name
                        agyHubClient.updateProjectSettings(
                            projectId = "default-cli-project",
                            projectName = projName,
                            folderUris = listOf(workspaceUri),
                            hubUrl = hubUrl
                        )
                    }
                    val updatedWithWs = conv.copy(workspaceUri = ai.antigem.data.agent.appWorkspaceUri(application, workspaceUri))
                    withContext(Dispatchers.Main) {
                        _currentConversation.value = updatedWithWs
                        _conversations.value = _conversations.value.map { if (it.id == updatedWithWs.id) updatedWithWs else it }
                    }
                }

                // Ensure persistent stream is active for this conversation
                if (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true) {
                    startPersistentStream(conv.id)
                }

                // Reset turn boundary and state for this active turn (a queued message does not start one now)
                if (!queued) {
                    currentTurnStartStep = totalStepsCount
                    hasStartedRunning = false
                    hasSeenTurnActivity = false
                }

                val currentAutoExecPolicy = securityManager.commandPolicy(conv)

                // project checkpoint (when on): the files right before Antigravity gets the message (local projects
                // only: a cloud chat's files are not on the bridge's machine). A queued one never holds anything up.
                if (clientMessageId != null && !conv.isCloud) {
                    val ws = _currentConversation.value?.takeIf { it.id == conv.id }?.workspaceUri?.takeIf { it.isNotBlank() } ?: conv.workspaceUri
                    val title = promptText ?: userPrompt
                    val checkpointRuntime = if (AuthPreferences.isRemoteEndpoint()) null else nativeRuntimeId(conv.id)
                    if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
                        val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
                        if (queued) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.AGY, conv.id, ws, clientMessageId, title, storage = storage)
                        else ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.AGY, conv.id, ws, clientMessageId, title, storage = storage)
                    }
                }

                deliveryAttempted = true
                var sendRes = agyHubClient.sendUserPrompt(
                    cascadeId = conv.id,
                    text = userPrompt,
                    modelEnum = modelEnum,
                    autoExecutionPolicy = currentAutoExecPolicy,
                    media = mediaItems,
                    hubUrl = hubUrl,
                    deliveryStrategy = deliveryStrategy,
                    clientMessageId = clientMessageId,
                    cloud = conv.isCloud
                )

                if (sendRes.isFailure) {
                    val err = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                    Log.e("ChatViewModel", "sendUserPrompt error: $err")
                    // If trajectory was not found on daemon (e.g. daemon restarted or session expired),
                    // attempt to re-start cascade and retry sending the prompt once!
                    // Never recreate a lost local trajectory automatically: it may
                    // belong to another HOME or service generation.
                    if (!ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                        (err.contains("trajectory not found", ignoreCase = true) || err.contains("not found", ignoreCase = true))) {
                        Log.i("ChatViewModel", "Trajectory not found on daemon. Attempting to restart cascade ${conv.id} and retry...")
                        val restartRes = agyHubClient.startCascade(
                            cascadeId = conv.id,
                            modelEnum = modelEnum,
                            workspaceUri = workspaceUri,
                            hubUrl = hubUrl,
                            cloudProjectId = conv.cloudProjectId
                        )
                        if (restartRes.isSuccess) {
                            knownDaemonCascadeIds.add(conv.id)
                            sendRes = agyHubClient.sendUserPrompt(
                                cascadeId = conv.id,
                                text = userPrompt,
                                modelEnum = modelEnum,
                                autoExecutionPolicy = currentAutoExecPolicy,
                                media = mediaItems,
                                hubUrl = hubUrl,
                                deliveryStrategy = deliveryStrategy,
                                clientMessageId = clientMessageId,
                                cloud = conv.isCloud
                            )
                        }
                    }
                }

                if (sendRes.isSuccess) {
                    if (!queued) onAccepted?.invoke(conv.id)
                    isPromptInFlight = false
                } else if (queued) {
                    failQueued(sendRes.exceptionOrNull()?.message ?: "Failed to send message")
                } else {
                    val rawErr = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                    // a cloud chat: Google's limits (busy, daily VM time, chat limits) in plain words
                    val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                    Log.e("ChatViewModel", "sendUserPrompt final error: $rawErr")
                    val formattedErr = ChatErrorPresentation(
                        title = when {
                            conv.isCloud -> "Cloud agent"
                            err.contains("auth", ignoreCase = true) -> "Authentication Required"
                            err.contains("quota", ignoreCase = true) || err.contains("credit", ignoreCase = true) || err.contains("429") -> "Quota Limit Exceeded"
                            err.contains("model not found", ignoreCase = true) -> "Model Not Found"
                            err.contains("connect", ignoreCase = true) || err.contains("network", ignoreCase = true) -> "Server Connection Error"
                            else -> "Message Delivery Error"
                        },
                        userMessage = err
                    ).marker()
                    withContext(Dispatchers.Main) {
                        clearOptimisticSend()
                        _isServerOnline.value = false
                        isPromptInFlight = false
                        _isStreaming.value = false
                        hasSeenTurnActivity = false
                        trajectoryEngine.cancelRunning()
                        updateAssistantMessage(
                            msgId = assistantMsgId,
                            content = formattedErr,
                            isStreaming = false,
                            forceImmediate = true
                        )
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!deliveryAttempted) onNotSent?.invoke(conv.id)
                Log.e("ChatViewModel", "sendUserPrompt exception: ${e.message}", e)
                if (queued) {
                    failQueued(e.message ?: "未知错误")
                    return@launch
                }
                val errorMessage = e.message ?: "未知错误"
                val formattedErr = ChatErrorPresentation(
                    title = "执行失败",
                    userMessage = errorMessage,
                    shortError = errorMessage,
                    fullError = e.stackTraceToString()
                ).marker()
                withContext(Dispatchers.Main) {
                    clearOptimisticSend()
                    _isServerOnline.value = false
                    isPromptInFlight = false
                    _isStreaming.value = false
                    hasSeenTurnActivity = false
                    trajectoryEngine.cancelRunning()
                    updateAssistantMessage(
                        msgId = assistantMsgId,
                        content = formattedErr,
                        isStreaming = false,
                        forceImmediate = true
                    )
                }
            }
        }
    }

    private var lastStreamUpdateTime = 0L

    private fun updateAssistantMessage(
        msgId: String,
        content: String,
        thought: String? = null,
        thoughtDuration: Long? = null,
        toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
        isStreaming: Boolean,
        tokenUsage: ai.antigem.domain.model.TokenUsage? = null,
        rawPayload: String? = null,
        forceImmediate: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!forceImmediate && isStreaming && (now - lastStreamUpdateTime < 30)) {
            return
        }
        lastStreamUpdateTime = now
        // Auto-extract chat title if present
        if (content.contains("<chat_title>", ignoreCase = true)) {
            val titleMatch = Regex("<chat_title>([\\s\\S]*?)</chat_title>", RegexOption.IGNORE_CASE).find(content)
            if (titleMatch != null) {
                val extractedTitle = titleMatch.groupValues[1].trim().replace("\"", "").replace("'", "")
                val conv = _currentConversation.value
                if (conv != null && extractedTitle.isNotBlank() && conv.title != extractedTitle) {
                    val updated = conv.copy(title = extractedTitle)
                    _currentConversation.value = updated
                    _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
                }
            }
        }

        val list = _messages.value.toMutableList()
        val index = list.indexOfFirst { it.id == msgId }
        if (index >= 0) {
            val existing = list[index]
            val finalToolCalls = if (toolCalls.isNotEmpty()) toolCalls else existing.toolCalls
            list[index] = existing.copy(
                content = content,
                thoughtText = thought?.ifEmpty { null } ?: existing.thoughtText,
                thoughtDurationMs = thoughtDuration ?: existing.thoughtDurationMs,
                toolCalls = finalToolCalls,
                isStreaming = isStreaming,
                tokenUsage = tokenUsage ?: existing.tokenUsage,
                rawPayload = rawPayload ?: existing.rawPayload
            )
            _messages.value = list
            android.util.Log.d("PERF_TRACE", "🌊 [Streaming Emit] ID=${msgId.take(8)}, len=${content.length}, isStreaming=$isStreaming")
        } else {
            val conv = _currentConversation.value
            if (conv != null) {
                val newMsg = ChatMessage(
                    id = msgId,
                    conversationId = conv.id,
                    role = MessageRole.ASSISTANT,
                    content = content,
                    toolCalls = toolCalls,
                    isStreaming = isStreaming
                )
                list.add(newMsg)
                _messages.value = list
            }
        }
    }

    override fun stopStreaming() {
        val conv = _currentConversation.value ?: return
        val pinned = pinCascadeAction(conv.id) ?: return
        val origin = conversationQueueOrigin(conv.id)
        backendScope.launch(pinned) {
            val result = agyHubClient.cancelCascadeInvocation(conv.id, origin.hub)
            if (result.isFailure) {
                uiHooks.onErrorMessage("无法确认 AGY 已取消任务：${result.exceptionOrNull()?.message ?: "原生服务未确认"}")
                return@launch
            }
            // RPC success acknowledges cancellation, not termination of all work.
            // Keep receiving native trajectory state, including final tool updates.
            if (_currentConversation.value?.id == conv.id && conversationQueueOrigin(conv.id) == origin &&
                (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true)) {
                startPersistentStream(conv.id)
            }
        }
    }

    fun applyQuotaSummary(summary: ai.antigem.domain.model.QuotaSummaryResponse) {
        _quotaSummary.value = summary
        recomputeQuotas()
    }

    /**
     * Each model's quota from its group (the user's choice in the model picker, else the automatic one). A group
     * without a 5-hour limit (Argon) has none here: the pill falls back to its weekly limit, never a made-up 5h.
     */
    private fun recomputeQuotas() {
        val summary = _quotaSummary.value ?: return
        val groups = ai.antigem.domain.model.AgyQuotaGroups.groups(summary)
        val overrides = ai.antigem.domain.model.ModelGroupPrefs.overrides(ai.antigem.domain.model.QuotaAgent.AGY).value
        val pill = ai.antigem.domain.model.ModelGroupPrefs.pillWindow(ai.antigem.domain.model.QuotaAgent.AGY).value
        _quotas.value = _availableModels.value.mapNotNull { model ->
            ai.antigem.domain.model.AgyQuotaGroups.groupOf(model, groups, overrides)?.toModelQuota(model.id, pill)
        }
    }

    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) {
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
                    if (current()) result.getOrNull()?.let(::applyQuotaSummary)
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
                            android.widget.Toast.makeText(application, msg, android.widget.Toast.LENGTH_LONG).show()
                        } else {
                            android.widget.Toast.makeText(application, R.string.native_agy_toast_quota_refreshed, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    /** A Hub interaction belongs to the native cascade that produced the displayed tool.
     * Keep the existing trajectory acknowledgement marker, but let native updates determine completion.
     */
    private fun submitHubInteraction(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        failureLabel: String,
        respondsToStep: Boolean = true,
        action: suspend (String, Int, String, String) -> Result<Unit>
    ) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex ?: return
        if (trajectoryEngine.conversationId != conv.id ||
            _messages.value.none { it.id == messageId && it.conversationId == conv.id }) return
        val trajectoryId = toolCall.trajectoryId?.takeIf { it.isNotBlank() } ?: trajectoryEngine.trajectoryId
        val pinned = pinCascadeAction(conv.id) ?: return
        val origin = conversationQueueOrigin(conv.id)
        if (respondsToStep) {
            if (!trajectoryEngine.userRespondedStepIndices.add(stepIndex)) return
            _messages.value = trajectoryEngine.toChatMessages(conv.id)
        }

        backendScope.launch(pinned) {
            val result = try {
                check(conversationQueueOrigin(conv.id) == origin) { "会话连接已切换。" }
                action(conv.id, stepIndex, trajectoryId, origin.hub)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            result.onFailure { failure ->
                val error = "$failureLabel：${failure.message ?: "Hub 未确认操作"}"
                Log.e("AgyChatBackend", error)
                if (_currentConversation.value?.id == conv.id && trajectoryEngine.conversationId == conv.id &&
                    conversationQueueOrigin(conv.id) == origin) {
                    if (respondsToStep) trajectoryEngine.unmarkStepResponded(stepIndex)
                    _messages.value = trajectoryEngine.toChatMessages(conv.id)
                    _conversationError.value = error
                }
                android.widget.Toast.makeText(application, error, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun hubInteractionType(toolCall: ai.antigem.domain.model.ToolCall): String =
        toolCall.interactionType ?: if (toolCall.name.startsWith("mcp_") ||
            toolCall.name in setOf("call_mcp_tool", "read_resource", "list_resources")) "mcp" else "permission"

    fun approveAndExecuteTerminalTool(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        scope: String? = null
    ) {
        submitHubInteraction(toolCall, messageId, "审批失败") { id, step, trajectory, hub ->
            val selected = scope ?: authPrefs.defaultApprovalScope.firstOrNull() ?: "PERMISSION_SCOPE_ONCE"
            val resolvedScope = if (toolCall.nativeApprovalScopes?.let { selected !in it } == true)
                "PERMISSION_SCOPE_ONCE" else selected
            agyHubClient.handleCascadeUserInteraction(
                cascadeId = id, stepIndex = step, trajectoryId = trajectory, allow = true,
                scope = resolvedScope, interactionType = hubInteractionType(toolCall), hubUrl = hub
            )
        }
    }

    fun rejectTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) {
        submitHubInteraction(toolCall, messageId, "拒绝失败") { id, step, trajectory, hub ->
            agyHubClient.handleCascadeUserInteraction(
                cascadeId = id, stepIndex = step, trajectoryId = trajectory, allow = false,
                userDenyInstruction = reason ?: "User rejected this command.",
                interactionType = hubInteractionType(toolCall), hubUrl = hub
            )
        }
    }

    fun approveAllPendingTools(list: List<PendingToolApproval>) {
        list.forEach { approval -> approveAndExecuteTerminalTool(approval.toolCall, approval.messageId, "PERMISSION_SCOPE_ONCE") }
    }

    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) {
        list.forEach { approval -> rejectTerminalTool(approval.toolCall, approval.messageId, reason) }
    }

    fun terminateRunningTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
        submitHubInteraction(toolCall, messageId, "终止工具失败", respondsToStep = false) { id, step, _, hub ->
            agyHubClient.cancelCascadeSteps(id, listOf(step), hub)
        }
    }

    fun proceedAfterTermination(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) {
        _terminatedToolDialog.value = null
        val conv = _currentConversation.value?.copy(modelId = _selectedModelId.value) ?: return
        val msg = _messages.value.find { it.id == messageId && it.conversationId == conv.id } ?: return
        val pinned = pinCascadeAction(conv.id) ?: return
        val currentHistory = _messages.value.filter { it.id != messageId }

        backendScope.launch(pinned) {
            val promptFeedback = if (!userInstructions.isNullOrBlank()) "\nUser Feedback: $userInstructions" else ""
            val syntheticHistory = currentHistory + listOf(
                ChatMessage(
                    conversationId = conv.id,
                    role = MessageRole.ASSISTANT,
                    content = "<execute_command>${toolCall.command}</execute_command>"
                ),
                ChatMessage(
                    conversationId = conv.id,
                    role = MessageRole.USER,
                    content = "[Terminal Command `${toolCall.command}` was terminated by user]:\n```\n${toolCall.output.ifEmpty { "(No output before termination)" }}\n```$promptFeedback"
                )
            )

            executeStream(
                conv = conv,
                currentHistory = syntheticHistory,
                existingAssistantMsgId = messageId,
                existingToolCalls = msg.toolCalls,
                priorTextPrefix = msg.content,
                pinnedOperation = pinned
            )
        }
    }

    fun submitUserChoices(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>,
        summaryDisplay: String
    ) {
        submitHubInteraction(toolCall, messageId, "提交问答失败") { id, step, trajectory, hub ->
            agyHubClient.handleAskQuestionInteraction(id, step, trajectory, responses, hub)
        }
    }

    fun skipUserChoices(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto> = emptyList()
    ) {
        val actualResponses = responses.ifEmpty {
            toolCall.questionnaire?.questions?.map { q ->
                ai.antigem.data.remote.dto.AskQuestionResponseItemDto(
                    question = q.prompt,
                    options = q.options.map { ai.antigem.data.remote.dto.AskQuestionOptionDto(id = it.id, text = it.label) },
                    isMultiSelect = if (q.isMultiSelect) true else null,
                    skipped = true
                )
            }.orEmpty()
        }
        submitHubInteraction(toolCall, messageId, "跳过问答失败") { id, step, trajectory, hub ->
            agyHubClient.handleAskQuestionInteraction(id, step, trajectory, actualResponses, hub)
        }
    }

    fun cancelUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
        submitHubInteraction(toolCall, messageId, "取消问答失败") { id, step, trajectory, hub ->
            agyHubClient.handleAskQuestionInteraction(id, step, trajectory, emptyList(), hub, cancelled = true)
        }
    }

    fun resetQuotaState() {
        quotaReadRevision.incrementAndGet()
        quotaAfterRunJobs.remove(presentedOrigin?.runtimeId)?.cancel()
        _isRefreshingModels.value = false
        _quotas.value = emptyList()
        _quotaSummary.value = null
    }

    /** Stops streaming the current AGY chat because another agent's chat is being opened. */
    override fun detach() {
        persistentStreamJob?.cancel()
        persistentStreamJob = null
        activeStreamConversationId = null
        currentAssistantMsgId = null
        isPromptInFlight = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _bridgeStatusMessage.value = null
        clearOptimisticSend()
        _streamRun.value = null
        _queuedMessages.value = emptyList()
    }

    fun dispose() {
        loginRevision.incrementAndGet()
        authReadRevision.incrementAndGet()
        quotaReadRevision.incrementAndGet()
        loginRpcJob?.cancel()
        quotaAfterRunJobs.values.forEach { it.cancel() }
        quotaAfterRunJobs.clear()
        agyBridgeService.clearNativeLoginFeedback()
        persistentStreamJob?.cancel()
        streamingJob?.cancel()
        // the singleton must not keep this backend (and its ViewModel) alive
        ai.antigem.data.remote.AgyAccounts.replyRunning = { false }
        ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime = { false }
    }
}
