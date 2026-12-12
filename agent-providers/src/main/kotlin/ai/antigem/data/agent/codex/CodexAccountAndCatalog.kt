package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.claude.BridgeStartup
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.dbl
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.codex.CodexChatBackend.*
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.collaborationMode
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.current
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.id
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.key
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.name
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.origin
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.owner
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.params
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.source
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.status
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.threadId

internal suspend fun CodexChatBackend.refreshStatusImpl(showProgress: Boolean) {
    val origin = defaultAccountScope()
    if (showProgress && _state.value != CodexState.READY) _state.value = CodexState.CHECKING
    val usesRust = client.usesRustRuntime()
    val result = BridgeStartup.readStatus(retry = !usesRust, onWaiting = {
        if (_state.value != CodexState.READY) _state.value = CodexState.CHECKING
    }, read = client::status)
    if (origin != defaultAccountScope()) return
    if (!usesRust && result.isSuccess) BridgeStartup.markReached()
    result
        .onSuccess { st ->
            _status.value = st
            if (!st.installed) {
                _state.value = CodexState.NOT_INSTALLED
                return
            }
            refreshAccount()
        }
        .onFailure { e ->
            val inactiveIdle = usesRust && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
            _state.value = when {
                e is CodexUnavailableException && e.disabled -> CodexState.DISABLED
                e is CodexUnavailableException && e.outdated -> CodexState.OUTDATED
                inactiveIdle -> CodexState.INACTIVE
                e is java.io.IOException -> CodexState.OFFLINE
                else -> CodexState.ERROR
            }
            _status.value = CodexStatus(error = if (inactiveIdle) null else e.message)
        }
}

internal fun CodexChatBackend.defaultAccountScope() : String =
    if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
    else ai.antigem.data.local.RuntimeEnvironments.current(application).id

internal suspend fun CodexChatBackend.refreshAccountImpl(ignoreTransientFailure: Boolean) {
    val origin = defaultAccountScope()
    val binding = try { client.captureLocalBinding() } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (origin == defaultAccountScope() && !ignoreTransientFailure) {
            val inactiveIdle = client.usesRustRuntime() && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
            _state.value = if (inactiveIdle) CodexState.INACTIVE else CodexState.ERROR
            _status.value = (_status.value ?: CodexStatus()).copy(error = if (inactiveIdle) null else failure.message)
        }
        return
    }
    refreshAccountOn(binding, origin, ignoreTransientFailure)
}

internal suspend fun CodexChatBackend.refreshAccountOn(binding: RustCodexRuntime.Binding?, origin: String,
        ignoreTransientFailure: Boolean = false) {
    fun current() = origin == defaultAccountScope() && controlsDefault(binding)
    if (!current()) return
    client.rpc("account/read", buildJsonObject { put("refreshToken", false) }, binding = binding)
        .onSuccess { res ->
            if (!current()) return@onSuccess
            val o = res.obj()
            val acc = o.o("account")
            val next = acc?.let { CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType")) }
            if (_account.value != next) _rateLimits.value = null
            _account.value = next
            _state.value = nativeAccountState(o)
            if (acc != null) refreshRateLimitsOn(binding, origin, next)
        }
        .onFailure { e ->
            if (!current() || ignoreTransientFailure) return@onFailure
            val inactiveIdle = client.usesRustRuntime() && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
            _state.value = if (inactiveIdle) CodexState.INACTIVE else CodexState.ERROR
            _status.value = (_status.value ?: CodexStatus()).copy(error = if (inactiveIdle) null else e.message)
        }
}

internal fun CodexChatBackend.nativeAccountState(response: JsonObject?) : CodexState = when {
    response?.o("account") != null -> CodexState.READY
    response?.str("requiresOpenaiAuth") == "true" -> CodexState.SIGNED_OUT
    response?.str("requiresOpenaiAuth") == "false" -> CodexState.READY
    else -> CodexState.CHECKING
}

/** Reads the usage limits again shortly (a burst of finished turns asks once). */
internal fun CodexChatBackend.refreshRateLimitsSoon(binding: RustCodexRuntime.Binding?) {
    if (limitsJob?.isActive == true) return
    val origin = defaultAccountScope()
    val account = _account.value
    limitsJob = backendScope.launch {
        delay(1_500)
        refreshRateLimitsOn(binding, origin, account)
    }
}

internal suspend fun CodexChatBackend.refreshRateLimitsImpl() {
    val origin = defaultAccountScope()
    val binding = try { client.captureLocalBinding() } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) { return }
    refreshRateLimitsOn(binding, origin, _account.value)
}

internal suspend fun CodexChatBackend.refreshRateLimitsOn(binding: RustCodexRuntime.Binding?, origin: String, account: CodexAccount?) {
    fun current() = origin == defaultAccountScope() && controlsDefault(binding) && _account.value == account
    if (!current() || account == null) return
    client.rpc("account/rateLimits/read", binding = binding).onSuccess { res ->
        if (current()) _rateLimits.value = limitsOf(res.obj().o("rateLimits"))
    }
}

internal fun CodexChatBackend.limitsOfImpl(o: JsonObject?) : CodexRateLimits? {
    if (o == null) return null
    fun window(w: JsonObject?) = w?.let { raw ->
        raw.dbl("usedPercent")?.let { used -> CodexLimitWindow(used, raw.long("windowDurationMins"), raw.long("resetsAt")) }
    }
    return CodexRateLimits(window(o.o("primary")), window(o.o("secondary")), o.str("planType"))
}

internal fun CodexChatBackend.publishLogin() {
    val selected = RustCodexRuntime.existingBinding(application)
    _login.value = if (AuthPreferences.isRemoteEndpoint()) loginAttempts[null]
        else selected?.let { loginAttempts[it] }
    _startingLogin.value = defaultAccountScope() in startingLogin
}

internal fun CodexChatBackend.startLoginImpl(deviceCode: Boolean) {
    val origin = defaultAccountScope()
    backendScope.launch(Dispatchers.IO) {
        val acquired = withContext(worker) {
            if (origin != defaultAccountScope()) return@withContext false
            if (!startingLogin.add(origin)) return@withContext false
            _startingLogin.value = true
            true
        }
        if (!acquired) return@launch
        var owner: RustCodexRuntime.Binding? = null
        var dispatched = false
        try {
            val type = if (deviceCode) "chatgptDeviceCode" else "chatgpt"
            val binding = client.captureLocalBinding()
            owner = binding
            val shouldDispatch = withContext(worker) {
                if (origin != defaultAccountScope() || !controlsDefault(binding)) return@withContext false
                if (loginAttempts[binding] != null) {
                    publishLogin()
                    return@withContext false
                }
                true
            }
            if (!shouldDispatch) return@launch
            dispatched = true
            val rpcResult = client.rpc("account/login/start", buildJsonObject { put("type", type) }, binding = binding)
            withContext(worker) {
                rpcResult
                    .onSuccess { res ->
                        val login = nativeLogin(res.obj(), binding)
                        if (login == null) {
                            _toasts.tryEmit("无法启动登录：Codex 未返回完整的授权信息。")
                            return@onSuccess
                        }
                        if (binding == null && origin != defaultAccountScope()) return@onSuccess
                        loginAttempts[binding] = login
                        publishLogin()
                        val completion = earlyLoginCompletions.remove(binding to login.loginId)
                        if (completion != null) completeLogin(login.loginId, completion, binding)
                    }
                    .onFailure { _toasts.tryEmit("无法启动登录：${it.message}") }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _toasts.tryEmit("无法启动登录：${failure.message}")
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + worker) {
                startingLogin.remove(origin)
                if (dispatched) earlyLoginCompletions.keys.removeAll { it.first === owner }
                publishLogin()
            }
        }
    }
}

internal fun CodexChatBackend.nativeLogin(result: JsonObject?, binding: RustCodexRuntime.Binding?) : CodexLogin? {
    val id = result.str("loginId")?.takeIf(String::isNotBlank) ?: return null
    val browser = result.str("authUrl")?.takeIf(String::isNotBlank)
    if (browser != null) return CodexLogin(id, browser, null, binding)
    val url = result.str("verificationUrl")?.takeIf(String::isNotBlank) ?: return null
    val code = result.str("userCode")?.takeIf(String::isNotBlank) ?: return null
    return CodexLogin(id, url, code, binding)
}

internal fun CodexChatBackend.cancelLoginImpl() {
    val login = _login.value ?: return
    val origin = defaultAccountScope()
    backendScope.launch(worker) {
        if (loginAttempts[login.binding] != login ||
            (login.binding == null && origin != defaultAccountScope())) return@launch
        client.rpc("account/login/cancel", buildJsonObject { put("loginId", login.loginId) }, binding = login.binding)
            .onSuccess { result ->
                if (loginAttempts[login.binding] != login) return@onSuccess
                when (result.obj().str("status")) {
                    "canceled", "notFound" -> {
                        loginAttempts.remove(login.binding)
                        publishLogin()
                    }
                    else -> _toasts.tryEmit("无法确认 Codex 登录已取消。")
                }
            }
            .onFailure {
                if (loginAttempts[login.binding] == login) _toasts.tryEmit("无法取消登录：${it.message}")
            }
    }
}

internal fun CodexChatBackend.completeLogin(id: String, params: JsonObject, binding: RustCodexRuntime.Binding?) {
    if (loginAttempts[binding]?.loginId != id) {
        val origin = binding?.runtime?.id ?: defaultAccountScope()
        if (origin in startingLogin && earlyLoginCompletions.size < 16) earlyLoginCompletions[binding to id] = params
        return
    }
    loginAttempts.remove(binding)
    publishLogin()
    if (params.str("success") == "true") {
        finishSuccessfulLogin(binding)
    } else {
        params.str("error")?.takeIf { it != "Login was not completed" }
            ?.let { _toasts.tryEmit("Codex 登录失败：$it") }
    }
}

internal fun CodexChatBackend.finishSuccessfulLogin(binding: RustCodexRuntime.Binding?) {
    _toasts.tryEmit("已登录 Codex")
    val origin = defaultAccountScope()
    backendScope.launch {
        if (origin == defaultAccountScope() && controlsDefault(binding)) {
            refreshAccountOn(binding, origin)
            if (origin == defaultAccountScope() && controlsDefault(binding)) refreshModels()
        }
        if (binding != null) refreshThreads(binding)
        else if (origin == defaultAccountScope() && controlsDefault(null)) refreshThreads()
    }
}

internal fun CodexChatBackend.logoutImpl() {
    val origin = defaultAccountScope()
    backendScope.launch(worker) {
        try {
            if (origin != defaultAccountScope()) return@launch
            val binding = client.captureLocalBinding()
            if (origin != defaultAccountScope() || !controlsDefault(binding)) return@launch
            client.rpc("account/logout", binding = binding)
                .onSuccess {
                    if (origin == defaultAccountScope() && controlsDefault(binding)) refreshAccountOn(binding, origin)
                }
                .onFailure { _toasts.tryEmit("无法退出登录：${it.message}") }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _toasts.tryEmit("无法退出登录：${failure.message}")
        }
    }
}

internal fun CodexChatBackend.modelCatalogScope() : String {
    if (AuthPreferences.isRemoteEndpoint()) return "remote:" + AuthPreferences.currentBridgeHttpUrl
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
    return nativeRuntimeId(conv?.id.orEmpty())
        ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
}

internal fun CodexChatBackend.restoreCachedCatalog(origin: String) : Boolean {
    val cached = bootCache.loadCatalog(origin) ?: return false
    modelEfforts = cached.efforts
    modelEffortDescriptions = cached.effortDescriptions
    modelDefaultEffort = cached.defaultEfforts
    _availableModels.value = cached.models
    val cur = _selectedModelId.value
    if (cur.isBlank() || cached.models.none { it.id == cur }) {
        _selectedModelId.value = prefs.model.value.takeIf { p -> cached.models.any { it.id == p } }
            ?: cached.models.firstOrNull { it.isDefault }?.id.orEmpty()
    }
    syncEfforts()
    return true
}

internal fun CodexChatBackend.modelCatalogThreadId() : String? = store.currentConversation.value?.takeIf {
    isFocusedNativeChat(it) && !it.id.startsWith("codex-new-")
}?.id

internal suspend fun CodexChatBackend.readNativeModels(binding: RustCodexRuntime.Binding?, provider: String? = null) : List<JsonObject> {
    val models = mutableListOf<JsonObject>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = client.rpc("model/list", buildJsonObject {
            put("limit", 100)
            provider?.let { put("modelProvider", it) }
            cursor?.let { put("cursor", it) }
        }, binding = binding).getOrThrow().obj()
        models.addAll(page.a("data").orEmpty().mapNotNull { it.obj() })
        cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() && it != "null" }
        if (cursor != null) check(seen.add(cursor)) { "Repeated Codex model cursor" }
    } while (cursor != null)
    return models.distinctBy { it.str("id") }
}

internal fun CodexChatBackend.refreshModelsImpl() {
    val origin = modelCatalogScope()
    val threadId = modelCatalogThreadId()
    val bindingThreadId = threadId ?: store.currentConversation.value?.takeIf {
        it.agent == AgentKind.CODEX && nativeRuntimeId(it.id) != null
    }?.id
    val owner = origin to threadId
    val revision = modelReadRevision.incrementAndGet()
    if (modelCatalogOwner != owner) {
        modelCatalogOwner = owner
        nativeModePresets.value = emptyList()
        publishNativeServiceTiers(emptyMap())
        if (threadId != null || !restoreCachedCatalog(origin)) {
            _availableModels.value = emptyList()
            modelEfforts = emptyMap()
            modelEffortDescriptions = emptyMap()
            modelDefaultEffort = emptyMap()
            _efforts.value = emptyList()
        }
    }
    backendScope.launch {
        _isRefreshingModels.value = true
        try {
            val binding = client.captureLocalBinding(bindingThreadId)
            fun current() = modelReadRevision.get() == revision && modelCatalogScope() == origin &&
                modelCatalogThreadId() == threadId &&
                (binding == null || (binding.runtime.id == origin && RustCodexRuntime.isActiveBinding(application, binding)))
            if (!current()) return@launch
            val provider = threadId?.let { id ->
                val response = client.rpc("thread/read", buildJsonObject { put("threadId", id) }, binding = binding)
                    .getOrThrow().obj()
                (response.o("thread").str("modelProvider") ?: response.str("modelProvider"))
                    ?.takeIf { it.isNotBlank() && it != "null" }
            }
            if (!current()) return@launch
            runCatching { readNativeModels(binding, provider) }
                .onSuccess { models ->
                    if (!current()) return@onSuccess
                    val raw = models.filter { it.str("hidden") != "true" && !it.str("id").isNullOrBlank() }
                    val nextEfforts = raw.associate { m ->
                        m.str("id").orEmpty() to m.a("supportedReasoningEfforts").orEmpty()
                            .mapNotNull { it.obj().str("reasoningEffort")?.takeIf(String::isNotBlank) }.distinct()
                    }
                    val nextEffortDescriptions = raw.associate { m ->
                        m.str("id").orEmpty() to m.a("supportedReasoningEfforts").orEmpty()
                            .mapNotNull { entry ->
                                val obj = entry.obj()
                                val key = obj.str("reasoningEffort")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                                val desc = obj.str("description")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                                key to desc
                            }.toMap()
                    }
                    val nextDefaults = raw.associate { m -> m.str("id").orEmpty() to m.str("defaultReasoningEffort").orEmpty() }
                    val list = raw.map { m ->
                        val id = m.str("id").orEmpty()
                        val modalities = m.a("inputModalities")
                        val supportsImages = modalities?.let { arr ->
                            arr.any { el -> (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.equals("image", ignoreCase = true) == true }
                        }
                        AiModel(
                            id = id,
                            displayName = m.str("displayName")?.ifBlank { null } ?: id,
                            family = ModelFamily.OTHER,
                            supportsThinking = nextEfforts[id].orEmpty().isNotEmpty(),
                            description = m.str("description").orEmpty(),
                            isDefault = m.str("isDefault") == "true",
                            key = id,
                            baseName = "OpenAI",
                            supportsImages = supportsImages
                        )
                    }
                    val tiers = readNativeServiceTiers(raw, binding)
                    if (!current()) return@onSuccess
                    modelEfforts = nextEfforts
                    modelEffortDescriptions = nextEffortDescriptions
                    modelDefaultEffort = nextDefaults
                    _availableModels.value = list
                    if (threadId == null && list.isNotEmpty()) {
                        bootCache.saveCatalog(origin, list, nextEfforts, nextEffortDescriptions, nextDefaults)
                    }
                    publishNativeServiceTiers(tiers)
                    _modelsError.value = if (list.isEmpty()) "没有可用的模型：请在 设置 → Codex 里登录 Codex。" else null
                    val cur = _selectedModelId.value
                    if (cur.isBlank() || list.none { it.id == cur }) {
                        val conv = store.currentConversation.value
                        if (conv?.agent != AgentKind.CODEX || conv.id !in created) {
                            _selectedModelId.value = prefs.model.value.takeIf { p -> list.any { it.id == p } }
                                ?: list.firstOrNull { it.isDefault }?.id.orEmpty()
                        }
                    }
                    syncEfforts()
                    // Optional discovery, as in the native TUI. Do not delay publishing models.
                    val presets = kotlinx.coroutines.withTimeoutOrNull(2_000) {
                        client.rpc("collaborationMode/list", buildJsonObject {}, binding = binding)
                            .getOrNull().obj().a("data").orEmpty().mapNotNull { it.obj() }
                            .filter { it.str("mode") in setOf("default", "plan") }
                    }.orEmpty()
                    if (current()) nativeModePresets.value = presets
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (current()) {
                        publishNativeServiceTiers(emptyMap())
                        nativeModePresets.value = emptyList()
                        _modelsError.value = it.message
                    }
                }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (modelReadRevision.get() == revision && modelCatalogScope() == origin && modelCatalogThreadId() == threadId)
                _modelsError.value = error.message
        } finally {
            if (modelReadRevision.get() == revision) _isRefreshingModels.value = false
        }
    }
}

/** The effort list of the selected model; blank or unsupported effort falls back to saved/default. */
internal fun CodexChatBackend.syncEfforts() {
    val model = _selectedModelId.value
    val list = modelEfforts[model].orEmpty()
    _efforts.value = list
    if (model in modelEfforts && list.isNotEmpty() && (_effort.value.isBlank() || _effort.value !in list)) {
        _effort.value = CodexPersistentModeOptions(list)
            .regularEffort(prefs.effort.value, modelDefaultEffort[model]).orEmpty()
    }
}

internal suspend fun CodexChatBackend.refreshThreadsPeriodically() {
    if (!client.usesRustRuntime()) return refreshThreads()
    val selected = ai.antigem.data.local.RuntimeEnvironments.current(application).id
    val focused = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }?.id?.let { nativeRuntimeId(it) }
    val active = setOf(selected, focused) + _conversations.value.filter { it.isRunning }.mapNotNull { nativeRuntimeId(it.id) }
    historyReads.refreshAll(RustCodexRuntime.activeBindings(application), { refreshThreads(it) }) { it?.runtime?.id in active }
}

internal fun CodexChatBackend.historyKeyImpl(binding: RustCodexRuntime.Binding?) =
    binding?.runtime?.id ?: "remote:" + AuthPreferences.currentBridgeHttpUrl

internal suspend fun CodexChatBackend.refreshThreadsImpl() = historyReads.refreshAll(
    if (client.usesRustRuntime()) RustCodexRuntime.activeBindings(application) else listOf(null), { refreshThreads(it) },
)

internal suspend fun CodexChatBackend.refreshThreads(binding: RustCodexRuntime.Binding?) = historyReads.refresh(
    binding, { binding == null || RustCodexRuntime.isActiveBinding(application, binding) },
    { startedAt -> readThreads(binding, startedAt) },
)

internal suspend fun CodexChatBackend.readThreads(binding: RustCodexRuntime.Binding?, startedAt: Long) {
    val base = listOf("cli", "vscode", "exec", "appServer")
    // subAgentThreadSpawn: agents a chat spawned, nested under it in the sidebar (review / compact threads stay out).
    // A Codex that does not know that kind yet gets the old list.
    var sources = buildJsonArray { (base + "subAgentThreadSpawn").forEach { add(JsonPrimitive(it)) } }
    fun listCall(src: kotlinx.serialization.json.JsonArray) = buildJsonObject {
        put("limit", 100); put("sortKey", "updated_at"); put("sourceKinds", src)
    }
    val res = client.rpc("thread/list", listCall(sources), binding = binding).getOrNull() ?: run {
        sources = buildJsonArray { base.forEach { add(JsonPrimitive(it)) } }
        client.rpc("thread/list", listCall(sources), binding = binding).getOrElse { return }
    }
    val archived = client.rpc("thread/list", buildJsonObject {
        put("limit", 50); put("sortKey", "updated_at"); put("archived", true); put("sourceKinds", sources)
    }, binding = binding).getOrNull()
    val list = res.obj().a("data").orEmpty().mapNotNull { conversationOf(it.obj(), false) } +
        archived.obj().a("data").orEmpty().mapNotNull { conversationOf(it.obj(), true) }
    val active = res.obj().a("data").orEmpty().mapNotNull { it.obj() }
        .filter { it.o("status").str("type") == "active" }.mapNotNull { it.str("id") }.toSet()
    withContext(worker) {
        if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return@withContext
        list.forEach { client.rememberThreadBinding(it.id, binding) }
        val scoped = list.filter { threadOnBinding(it.id, binding) }
        val listedIds = scoped.mapTo(HashSet()) { it.id }
        created.addAll(listedIds)
        running.removeAll { it !in active && it in listedIds }
        running.addAll(active.intersect(listedIds))
        conversationCatalog.localRows.keys.removeAll(listedIds)
        val normalComplete = res.obj().str("nextCursor").let { it.isNullOrBlank() || it == "null" }
        val archiveComplete = archived != null && archived.obj().str("nextCursor").let { it.isNullOrBlank() || it == "null" }
        val retained = conversationCatalog.nativeRows.filter { old ->
            old.id !in listedIds && (!threadOnBinding(old.id, binding) ||
                if (old.archived) !archiveComplete else !normalComplete)
        }
        conversationCatalog.publish(retained + scoped)
        if (binding != null) historyReads.record(binding, startedAt)
    }
}

/** Only native ancestry establishes ownership; a fork or a similar title is not a child. */
internal fun CodexChatBackend.nativeParentId(t: JsonObject?) : String? {
    val source = t.o("source").o("subAgent")
    val spawn = source.o("threadSpawn") ?: source.o("thread_spawn")
    return (t.str("parentThreadId") ?: spawn.str("parentThreadId") ?: spawn.str("parent_thread_id"))
        ?.takeIf { it.isNotBlank() && it != "null" && it != t.str("id") }
}

internal fun CodexChatBackend.updateThreadSummary(id: String, thread: JsonObject?, binding: RustCodexRuntime.Binding?) : Boolean {
    if (thread.str("id") != id || !threadOnBinding(id, binding)) return false
    if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return false
    val previous = conversationCatalog.nativeRows.firstOrNull { it.id == id }
    val summary = conversationOf(thread, previous?.archived ?: false) ?: return false
    created.add(id)
    conversationCatalog.acknowledge(summary)
    return true
}

internal fun CodexChatBackend.conversationOf(t: JsonObject?, archived: Boolean) : Conversation? {
    val id = t.str("id") ?: return null
    val cwd = t.str("cwd").orEmpty()
    // the preview is the first message as sent: its hidden blocks (even cut off) never become the title
    val title = t.str("name")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() }
        ?: t.str("preview")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.lines()?.firstOrNull { it.isNotBlank() }?.trim()?.let { if (it.length > 60) it.take(60) + "…" else it }
        ?: "New Chat"
    // a spawned sub-agent: {"source": {"subAgent": {"thread_spawn": {parent_thread_id, depth, agent_nickname, agent_role}}}}
    val subAgent = t.o("source").o("subAgent")
    val spawn = subAgent.o("threadSpawn") ?: subAgent.o("thread_spawn")
    val parent = nativeParentId(t)
    return Conversation(
        id = id,
        title = title,
        modelId = t.str("model").orEmpty(),
        sessionId = id,
        createdAt = (t.long("createdAt") ?: 0L) * 1000,
        updatedAt = (t.long("updatedAt") ?: t.long("createdAt") ?: 0L) * 1000,
        isRunning = t.o("status").str("type") == "active",
        workspaceUri = directoryPreferences.getString("workspace:$id", null)
            ?: if (cwd.isBlank()) "" else "file://$cwd",
        workingDirectory = directoryPreferences.getString("cwd:$id", null)?.takeIf { it.isNotBlank() },
        parentConversationId = parent,
        subagentRole = if (parent == null) null else (t.str("agentNickname") ?: spawn.str("agent_nickname") ?: t.str("agentRole") ?: spawn.str("agent_role")),
        subagentTypeName = if (parent == null) null else (t.str("agentRole") ?: spawn.str("agent_role")),
        nestingDepth = (spawn.long("depth") ?: 0L).toInt(),
        agent = AgentKind.CODEX,
        archived = archived
    )
}

