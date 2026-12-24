package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.nativeAuthMessages
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.longOrNull
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.ModelCatalogBridgeClient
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
import ai.antigem.data.agent.codex.CodexSessionFacade.*

internal suspend fun CodexSessionFacade.refreshStatusImpl(showProgress: Boolean) {
    val origin = defaultAccountScope()
    if (showProgress && _state.value != CodexState.READY) _state.value = CodexState.CHECKING
    val usesRust = client.usesRustRuntime()
    if (usesRust && RustCodexRuntime.existingBinding(application, origin) == null &&
        !ai.antigem.data.local.LocalAgentLifecycleSignal.isFocused(AgentKind.CODEX, origin)) {
        val hasLocalAuth = ai.antigem.data.local.AgentAccountVault.hasLiveCredentials(
            application, ai.antigem.data.local.AgentAccountVault.VaultProvider.CODEX,
        )
        if (_login.value == null && !(hasLocalAuth && _state.value == CodexState.READY)) {
            markInactiveIfIdle()
            return
        }
    }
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
            if (!usesRust || RustCodexRuntime.existingBinding(application) != null) refreshAccount()
        }
        .onFailure { e ->
            val inactiveIdle = usesRust && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
            _state.value = when {
                e is CodexUnavailableException && e.disabled -> CodexState.DISABLED
                e is CodexUnavailableException && e.outdated -> CodexState.OUTDATED
                inactiveIdle -> CodexState.INACTIVE
                else -> CodexState.OFFLINE
            }
            _status.value = CodexStatus(error = if (inactiveIdle) null else e.message)
        }
}

internal fun CodexSessionFacade.defaultAccountScope() : String =
    if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
    else ai.antigem.data.local.RuntimeEnvironments.current(application).id

internal suspend fun CodexSessionFacade.refreshAccountImpl(ignoreTransientFailure: Boolean) {
    val origin = defaultAccountScope()
    // Status/settings reads must not reacquire a CLI between observing it and issuing the RPC.
    val binding = if (client.usesRustRuntime()) RustCodexRuntime.existingBinding(application, origin) ?: return
        else null
    refreshAccountOn(binding, origin, ignoreTransientFailure)
}

internal suspend fun CodexSessionFacade.refreshAccountOn(binding: RustCodexRuntime.Binding?, origin: String,
        ignoreTransientFailure: Boolean = false) {
    fun current() = origin == defaultAccountScope() && controlsDefault(binding)
    if (!current()) return
    (if(client.usesNativeAuth())nativeAuthAction("status",buildJsonObject{put("refreshToken",false)},binding).map{it.obj()?.get("result")?:it}else client.rpc("account/read",buildJsonObject{put("refreshToken",false)},binding=binding))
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
            _state.value = if (inactiveIdle) CodexState.INACTIVE else CodexState.OFFLINE
            _status.value = (_status.value ?: CodexStatus()).copy(error = if (inactiveIdle) null else e.message)
        }
}

internal fun CodexSessionFacade.nativeAccountState(response: JsonObject?) : CodexState = when {
    response?.o("account") != null -> CodexState.READY
    response?.str("requiresOpenaiAuth") == "true" -> CodexState.SIGNED_OUT
    response?.str("requiresOpenaiAuth") == "false" -> CodexState.READY
    else -> CodexState.CHECKING
}

/** Reads the usage limits again shortly (a burst of finished turns asks once). */
internal fun CodexSessionFacade.refreshRateLimitsSoon(binding: RustCodexRuntime.Binding?) {
    if (limitsJob?.isActive == true) return
    val origin = defaultAccountScope()
    val account = _account.value
    limitsJob = backendScope.launch {
        delay(1_500)
        refreshRateLimitsOn(binding, origin, account)
    }
}

internal suspend fun CodexSessionFacade.refreshRateLimitsImpl() {
    val origin = defaultAccountScope()
    val binding = if (client.usesRustRuntime()) {
        RustCodexRuntime.existingBinding(application, origin) ?: return
    } else null
    refreshRateLimitsOn(binding, origin, _account.value)
}

internal suspend fun CodexSessionFacade.refreshRateLimitsOn(binding: RustCodexRuntime.Binding?, origin: String, account: CodexAccount?) {
    fun current() = origin == defaultAccountScope() && controlsDefault(binding) && _account.value == account
    if (!current() || account == null) return
    (if(client.usesNativeAuth())nativeAuthAction("rate_limits",buildJsonObject{},binding).map{it.obj()?.get("result")?:it}else client.rpc("account/rateLimits/read",binding=binding)).onSuccess { res ->
        if (current()) _rateLimits.value = limitsOf(res.obj().o("rateLimits"))
    }
}

internal fun CodexSessionFacade.limitsOfImpl(o: JsonObject?) : CodexRateLimits? {
    if (o == null) return null
    fun window(w: JsonObject?) = w?.let { raw ->
        raw.dbl("usedPercent")?.let { used -> CodexLimitWindow(used, raw.long("windowDurationMins"), raw.long("resetsAt")) }
    }
    return CodexRateLimits(window(o.o("primary")), window(o.o("secondary")), o.str("planType"))
}

private fun CodexSessionFacade.nativeAuthScope():String=defaultAccountScope()+":"+ai.antigem.data.local.RustPublicServices.sharedBridgeScope()+":"+if(AuthPreferences.isRemoteEndpoint())"default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(application)
private fun CodexSessionFacade.nativeAuthHeaders(binding:RustCodexRuntime.Binding?)=binding?.let{mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to it.generation.toString())}.orEmpty()
private suspend fun CodexSessionFacade.nativeAuthAction(action:String,params:JsonObject,binding:RustCodexRuntime.Binding?,generation:Long?=binding?.generation):Result<JsonElement>{
    val scope=nativeAuthScope();val profile=binding?.profile?:"default";val runtime=binding?.runtime?.id
    fun current()=scope==nativeAuthScope()&&controlsDefault(binding)
    val data=JsonObject(params+(generation?.let{mapOf("generation" to JsonPrimitive(it))}?:emptyMap()))
    return AgclioV2ServicesClient.forPinnedSharedBridge().providerAuthAction(ProviderId.CODEX,action,data,profile,runtime,nativeAuthHeaders(binding),::current)
}
internal fun CodexSessionFacade.nativeLoginEvents(binding:RustCodexRuntime.Binding?):kotlinx.coroutines.flow.Flow<JsonObject>{
    val scope=nativeAuthScope();return nativeAuthMessages(ProviderId.CODEX,"login-watch",binding?.profile?:"default",binding?.runtime?.id,extraHeaders=nativeAuthHeaders(binding),mayDispatch={scope==nativeAuthScope()&&controlsDefault(binding)})
}
internal fun CodexSessionFacade.projectNativeLogin(transaction:JsonObject,binding:RustCodexRuntime.Binding?,requestedId:String?=null){
    val generation=(transaction["generation"] as? JsonPrimitive)?.longOrNull?:return
    if(!controlsDefault(binding)||binding?.generation?.let{it!=generation}==true)return
    val scope=nativeAuthScope();val previous=_login.value?.takeIf{it.nativeGeneration==generation&&it.nativeScope==scope}
    val active=nativeLogin(transaction["loginStart"] as? JsonObject,binding)?.copy(nativeGeneration=generation,nativeScope=scope)
    _login.value=active
    val completed=transaction["loginCompletion"] as? JsonObject;val id=completed?.str("loginId")
    if(id!=null&&(id==previous?.loginId||id==requestedId)&&active?.loginId!=id){
        val notice=Triple(scope,generation,id);if(lastNativeLoginNotice==notice)return;lastNativeLoginNotice=notice
        if(completed.str("success")=="true")finishSuccessfulLogin(binding)
        else completed.str("error")?.takeIf{it!="Login was not completed"}?.let{_toasts.tryEmit("Codex 登录失败：$it")}
    }
}
internal fun CodexSessionFacade.publishLogin() {
    val selected = RustCodexRuntime.existingBinding(application)
    if(client.usesNativeAuth()){
        if(_login.value?.let{it.nativeScope!=nativeAuthScope()||it.binding!=selected}==true)_login.value=null
        _startingLogin.value=defaultAccountScope() in startingLogin
        return
    }
    _login.value = if (AuthPreferences.isRemoteEndpoint()) loginAttempts[null]
        else selected?.let { loginAttempts[it] }
    _startingLogin.value = defaultAccountScope() in startingLogin
}

internal fun CodexSessionFacade.startLoginImpl(deviceCode: Boolean) {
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
                if ((if(client.usesNativeAuth())_login.value else loginAttempts[binding]) != null) {
                    publishLogin()
                    return@withContext false
                }
                true
            }
            if (!shouldDispatch) return@launch
            dispatched = true
            if(client.usesNativeAuth()){
                val receipt=nativeAuthAction("login-start",buildJsonObject{put("type",type)},binding).getOrThrow().obj()?:error("Codex native login receipt missing")
                withContext(worker){if(origin==defaultAccountScope()&&controlsDefault(binding)){
                    val transaction=receipt["transaction"] as? JsonObject?:error("Codex native transaction missing")
                    projectNativeLogin(transaction,binding,receipt.o("result").str("loginId"))
                }}
                return@launch
            }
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

internal fun CodexSessionFacade.nativeLogin(result: JsonObject?, binding: RustCodexRuntime.Binding?) : CodexLogin? {
    val id = result.str("loginId")?.takeIf(String::isNotBlank) ?: return null
    val browser = result.str("authUrl")?.takeIf(String::isNotBlank)
    if (browser != null) return CodexLogin(id, browser, null, binding)
    val url = result.str("verificationUrl")?.takeIf(String::isNotBlank) ?: return null
    val code = result.str("userCode")?.takeIf(String::isNotBlank) ?: return null
    return CodexLogin(id, url, code, binding)
}

internal fun CodexSessionFacade.cancelLoginImpl() {
    val login = _login.value ?: return
    val origin = defaultAccountScope()
    backendScope.launch(worker) {
        if(client.usesNativeAuth()){
            if(login.nativeScope!=nativeAuthScope()||login.nativeGeneration==null||!controlsDefault(login.binding))return@launch
            nativeAuthAction("login-cancel",buildJsonObject{put("loginId",login.loginId)},login.binding,login.nativeGeneration).onSuccess{raw->
                val receipt=raw.obj();val transaction=receipt.o("transaction");if(transaction!=null)projectNativeLogin(transaction,login.binding)
                if(receipt.o("result").str("status") !in setOf("canceled","notFound"))_toasts.tryEmit("无法确认 Codex 登录已取消。")
            }.onFailure{_toasts.tryEmit("无法取消登录：${it.message}")}
            return@launch
        }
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

internal fun CodexSessionFacade.completeLogin(id: String, params: JsonObject, binding: RustCodexRuntime.Binding?) {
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

internal fun CodexSessionFacade.finishSuccessfulLogin(binding: RustCodexRuntime.Binding?) {
    _toasts.tryEmit("已登录 Codex")
    val origin = defaultAccountScope()
    backendScope.launch {
        if (origin == defaultAccountScope() && controlsDefault(binding)) {
            refreshAccountOn(binding, origin)
            if (origin == defaultAccountScope() && controlsDefault(binding)) refreshModels()
        }
        rustBackend.refreshSessions()
        ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(application))
    }
}

internal fun CodexSessionFacade.logoutImpl() {
    val origin = defaultAccountScope()
    backendScope.launch(worker) {
        try {
            if (origin != defaultAccountScope()) return@launch
            val binding = client.captureLocalBinding()
            if (origin != defaultAccountScope() || !controlsDefault(binding)) return@launch
            (if(client.usesNativeAuth())nativeAuthAction("logout",buildJsonObject{},binding)else client.rpc("account/logout",binding=binding))
                .onSuccess {
                    if (origin == defaultAccountScope() && controlsDefault(binding)) refreshAccountOn(binding, origin)
                    ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(application))
                }
                .onFailure { _toasts.tryEmit("无法退出登录：${it.message}") }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _toasts.tryEmit("无法退出登录：${failure.message}")
        }
    }
}

internal fun CodexSessionFacade.modelCatalogScope() : String {
    if (AuthPreferences.isRemoteEndpoint()) return "remote:" + AuthPreferences.currentBridgeHttpUrl
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
    return nativeRuntimeId(conv?.id.orEmpty())
        ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
}

internal fun CodexSessionFacade.modelCatalogThreadId() : String? = store.currentConversation.value?.takeIf {
    isFocusedNativeChat(it) && !it.id.startsWith("codex-new-")
}?.id

internal fun CodexSessionFacade.persistCodexDefault(id: String, value: String) {
    val origin = modelCatalogScope()
    val binding = if (client.usesRustRuntime()) RustCodexRuntime.existingBinding(application, origin) else null
    if (client.usesRustRuntime() && binding == null) return
    val profile = binding?.profile ?: "default"
    fun current() = modelCatalogScope() == origin && (binding == null ||
        (ai.antigem.data.local.AgentPersistentStorage.activeProfile(application) == profile && RustCodexRuntime.isActiveBinding(application, binding)))
    val token = "$profile:$origin:${binding?.generation}"
    val headers = binding?.let { mapOf(ai.antigem.data.session.AgclioSessionClient.CODEX_GENERATION_HEADER to it.generation.toString()) }.orEmpty()
    backendScope.launch {
        try {
            prefs.write(token,id,value, { action, args -> rustBackend.providerAction(action,args,origin.takeUnless { it.startsWith("remote:") },headers) }, ::current)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { if (current()) _toasts.tryEmit(error.message ?: "Codex defaults were not saved") }
    }
}

internal fun CodexSessionFacade.refreshModelsImpl() {
    val origin = modelCatalogScope()
    val threadId = modelCatalogThreadId()
    val bindingThreadId = threadId ?: store.currentConversation.value?.takeIf {
        it.agent == AgentKind.CODEX && nativeRuntimeId(it.id) != null
    }?.id
    val owner = origin to threadId
    val revision = modelReadRevision.incrementAndGet()
    if (modelCatalogOwner != owner) {
        modelCatalogOwner = owner
        nativeModePresets.value = null
        publishNativeServiceTiers(emptyMap())
        _availableModels.value = emptyList()
        modelEfforts = emptyMap()
        modelEffortDescriptions = emptyMap()
        modelDefaultEffort = emptyMap()
        _efforts.value = emptyList()
    }
    backendScope.launch {
        _isRefreshingModels.value = true
        try {
            val binding = if (client.usesRustRuntime()) {
                RustCodexRuntime.existingBinding(application, origin) ?: return@launch
            } else client.captureLocalBinding(bindingThreadId)
            fun current() = modelReadRevision.get() == revision && modelCatalogScope() == origin &&
                modelCatalogThreadId() == threadId &&
                (binding == null || (binding.runtime.id == origin && RustCodexRuntime.isActiveBinding(application, binding)))
            if (!current()) return@launch
            val reply = rustBackend.readProviderControls(threadId, origin.takeUnless { it.startsWith("remote:") },
                binding?.let { mapOf(ai.antigem.data.session.AgclioSessionClient.CODEX_GENERATION_HEADER to it.generation.toString()) }.orEmpty()).getOrThrow()
            check(reply.source=="native"){reply.catalogError?:"Codex native controls unavailable"}
            val catalog=reply.catalog
            if (!current()) return@launch
            val profile=binding?.profile ?: reply.profile
            val token="$profile:$origin:${binding?.generation}"
            val headers=binding?.let { mapOf(ai.antigem.data.session.AgclioSessionClient.CODEX_GENERATION_HEADER to it.generation.toString()) }.orEmpty()
            prefs.refresh(token,catalog.nativeExt.obj()?.get("chatDefaults"),binding != null,
                { action,args -> rustBackend.providerAction(action,args,origin.takeUnless { it.startsWith("remote:") },headers) }, ::current)
            if (!current()) return@launch
            runCatching { catalog.nativeExt.obj().a("models").orEmpty().mapNotNull { it.obj() } }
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
                    val tiers = projectNativeServiceTiers(catalog.nativeExt.obj().o("serviceTiersByModel"))
                    if (!current()) return@onSuccess
                    modelEfforts = nextEfforts
                    modelEffortDescriptions = nextEffortDescriptions
                    modelDefaultEffort = nextDefaults
                    _availableModels.value = list
                    if (threadId == null && list.isNotEmpty()) {
                        ModelCatalogBridgeClient.localStorageScope()?.let { scope ->
                            val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("codex", origin)
                            val modelObjs = list.take(100).map { m ->
                                buildJsonObject {
                                    put("id", m.id)
                                    put("key", m.key)
                                    put("displayName", m.displayName)
                                    put("baseName", m.baseName)
                                    put("family", m.family.name)
                                    put("isDefault", m.isDefault)
                                    put("supportsImages", m.supportsImages)
                                    put("efforts", buildJsonArray { nextEfforts[m.id].orEmpty().forEach { add(JsonPrimitive(it)) } })
                                    put("effortDescriptions", buildJsonObject {
                                        nextEffortDescriptions[m.id].orEmpty().forEach { (k, v) -> put(k, v) }
                                    })
                                    put("defaultEffort", nextDefaults[m.id].orEmpty())
                                }
                            }
                            backendScope.launch(Dispatchers.IO) {
                                ModelCatalogBridgeClient.upsertCatalog(
                                    provider = providerKey,
                                    models = modelObjs,
                                    defaultFamily = ModelFamily.OTHER.name,
                                    defaultBaseName = "OpenAI",
                                    maxCount = 100,
                                    scope = scope,
                                )
                            }
                        }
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
                    val presets = catalog.nativeExt.obj().a("modes")?.mapNotNull { it.obj() }?.filter { it.codexModeId() != null }
                    if (current()) nativeModePresets.value = presets
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (current()) {
                        publishNativeServiceTiers(emptyMap())
                        nativeModePresets.value = null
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

internal fun CodexSessionFacade.syncEfforts() {
    _efforts.value = modelEfforts[_selectedModelId.value].orEmpty()
}

internal fun CodexSessionFacade.nativeParentId(t: JsonObject?) : String? {
    val source = t.o("source").o("subAgent")
    val spawn = source.o("threadSpawn") ?: source.o("thread_spawn")
    return (t.str("parentThreadId") ?: spawn.str("parentThreadId") ?: spawn.str("parent_thread_id"))
        ?.takeIf { it.isNotBlank() && it != "null" && it != t.str("id") }
}

internal suspend fun CodexSessionFacade.nativeThreadAccountImpl(threadId: String): CodexSessionFacade.NativeThreadAccount? {
    val runtimeId = nativeRuntimeId(threadId) ?: return null
    val offline = CodexSessionFacade.NativeThreadAccount(CodexState.OFFLINE, null, null)
    val binding = RustCodexRuntime.existingBinding(application, runtimeId) ?: return offline
    val accountResult = client.rpc("account/read", buildJsonObject { put("refreshToken", false) },
        timeoutMs = 12_000, binding = binding)
    val response = accountResult.getOrNull().obj() ?: run {
        val failure = accountResult.exceptionOrNull()
        val isTransientTimeout = failure is java.net.SocketTimeoutException ||
            failure is kotlinx.coroutines.TimeoutCancellationException ||
            failure?.message.orEmpty().let { it.contains("timeout", ignoreCase = true) || it.contains("timed out", ignoreCase = true) }
        if (isTransientTimeout && RustCodexRuntime.isActiveBinding(application, binding) && nativeRuntimeId(threadId) == runtimeId) {
            return _focusedNativeAccount.value?.takeIf { it.first == threadId && it.second.state != CodexState.OFFLINE }?.second
                ?: CodexSessionFacade.NativeThreadAccount(CodexState.CHECKING, null, null)
        }
        return offline
    }
    val account = response.o("account")?.let {
        CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType"))
    }
    val limits = if (account != null) client.rpc("account/rateLimits/read",
        timeoutMs = 10_000, binding = binding).getOrNull()?.obj()?.o("rateLimits")?.let { limitsOf(it) } else null
    if (!RustCodexRuntime.isActiveBinding(application, binding) || nativeRuntimeId(threadId) != runtimeId) return offline
    return CodexSessionFacade.NativeThreadAccount(nativeAccountState(response), account, limits)
}

internal suspend fun CodexSessionFacade.refreshFocusedNativeAccountImpl(threadId: String) {
    if (nativeRuntimeId(threadId) == defaultAccountScope()) {
        refreshRateLimits()
        return
    }
    val snapshot = nativeThreadAccount(threadId)
    if (store.currentConversation.value?.id == threadId) {
        _focusedNativeAccount.value = snapshot?.let { threadId to it }
    }
}

internal suspend fun CodexSessionFacade.verifyNativeTuiHandoffImpl(threadId: String): Result<Unit> = runCatching {
    requireCurrentCodexThread(threadId)
    val raw = client.rpc("thread/read", buildJsonObject { put("threadId", threadId) }, timeoutMs = 5_000).getOrThrow()
    val thread = raw.obj().o("thread")
    check(thread.str("id") == threadId) { "无法确认当前 Codex 会话身份。" }
    check(thread.o("status").str("type") in setOf("idle", "notLoaded")) {
        "官方服务尚未确认会话空闲，请等待任务结束或打开独立终端。"
    }
}
