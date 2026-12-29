package com.agclio.data.agent.dsh

import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlBinding
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentControlRequest
import com.agclio.data.agent.AgentControlScope
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.remote.SlashCommandItem
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.nativeAuthMessages
import com.agclio.data.session.BridgeApiException
import com.agclio.protocol.dsh.DshRemoteException
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.SessionKey
import com.agclio.data.session.toChatMessage
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ModelFamily
import com.agclio.domain.model.QueuedMessage
import com.agclio.domain.model.QueuedMessageDelivery
import com.agclio.protocol.dsh.DshAccountStatus
import com.agclio.protocol.dsh.DshAgentPreset
import com.agclio.protocol.dsh.DshExtensionsProtocol
import com.agclio.protocol.dsh.DshGoalState
import com.agclio.protocol.dsh.DshActionCard
import com.agclio.protocol.dsh.DshSettingsNamespace
import com.agclio.protocol.dsh.DshSettingsOp
import com.agclio.protocol.dsh.DshAgentTeamState
import com.agclio.protocol.dsh.DshTeamTask
import com.agclio.protocol.dsh.DshSessionRefCandidate
import com.agclio.protocol.dsh.DshModelCatalog
import com.agclio.protocol.dsh.DshModelSpec
import com.agclio.protocol.dsh.DshProviderCatalog
import com.agclio.protocol.dsh.DshModelSelection
import com.agclio.protocol.dsh.DshPermissionPreset
import com.agclio.protocol.dsh.DshProtocol
import com.agclio.protocol.dsh.DshQuestionAnswer
import com.agclio.protocol.dsh.DshUserQuestionRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Android controls and display for an existing Rust-owned DSH chat. No DSH socket or daemon ownership. */
class DshNativeChat(
    val backend: RustAgentChatBackend,
    private val client: AgclioSessionClient,
    private val profile: () -> String,
    private val runtime: () -> String?,
    private val warm: suspend (String?, Boolean) -> String?,
    private val scope: CoroutineScope,
    val remoteRoute: DshRemoteChatRoute? = null,
) {
    private val catalog = MutableStateFlow(DshModelCatalog())
    private val permissions = MutableStateFlow<List<DshPermissionPreset>>(emptyList())
    private val agents = MutableStateFlow<List<DshAgentPreset>>(emptyList())
    val modelCatalog: StateFlow<DshModelCatalog> = catalog.asStateFlow()
    val permissionPresets = permissions.asStateFlow()
    val agentPresets = agents.asStateFlow()
    val activePermission = backend.nativeExt.map { it.obj("permissions").str("currentValue").orEmpty() }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), "")
    val reasoning = backend.nativeExt.map { it.obj("modelSelection").obj("next").str("reasoningEffort").orEmpty() }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), "")
    private val _commands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val commands: StateFlow<List<SlashCommandItem>> = _commands.asStateFlow()
    private val refreshGate = Mutex()
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    val models = catalog.map { value ->
        value.providers.filter { it.available }.flatMap { provider ->
            provider.models.map { model ->
                AiModel(
                    id = model.compositeId, displayName = model.displayName, family = ModelFamily.OTHER,
                    description = provider.name, supportsThinking = model.reasoningEfforts.any { it != "off" },
                    isDefault = value.defaultSelection?.compositeId == model.compositeId,
                    supportsImages = model.supportsImages, nativeMaxTokens = model.contextWindow,
                    nativeMaxOutputTokens = model.maxOutputTokens,
                )
            }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val current = backend.currentConversation.map { it?.takeIf { chat -> chat.agent == com.agclio.domain.model.AgentKind.DSH && chat.acpProvider == null } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val pending = combine(current, backend.nativeExt, backend.pendingApprovals) { chat, wire, items ->
        val id = chat?.id?.takeIf { backend.dshFocusToken(it) != null } ?: return@combine DshPendingInteractions()
        val approvals = items.mapNotNull { item ->
            val native = (item.payload as? JsonObject).orEmptyObject()
            val payload = (native["payload"] as? JsonObject) ?: return@mapNotNull null
            item.takeIf { native.str("event") == "approval/request" }
                ?.let { DshProtocol.decodeApprovalRequest(it.requestId, id, payload) }
        }
        val waiting = items.mapNotNull { item ->
            val native = (item.payload as? JsonObject).orEmptyObject()
            val payload = (native["payload"] as? JsonObject) ?: return@mapNotNull null
            item.takeIf { native.str("event") == "user-questions/request" }
                ?.let { DshProtocol.decodeUserQuestionRequest(it.requestId, id, payload) }
        }
        val continued = wire.obj("userQuestions").array("active").mapNotNull {
            val entry = it as? JsonObject ?: return@mapNotNull null
            val call = entry.str("callId") ?: return@mapNotNull null
            if (entry.str("state") != "continued" || waiting.any { row -> row.waitCallId == call || row.callId == call }) {
                return@mapNotNull null
            }
            DshProtocol.decodeUserQuestionRequest(call, id, entry).takeIf { row -> row.questions.isNotEmpty() }
        }
        DshPendingInteractions(approvals, waiting + continued)
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), DshPendingInteractions())

    val plan = backend.planModeActive
    val goalState: StateFlow<DshGoalState?> = combine(current, backend.nativeExt) { chat, wire ->
        if (chat == null || backend.dshFocusToken(chat.id) == null) null
        else DshExtensionsProtocol.decodeGoalState(wire.objOrNull()?.get("goal"))
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)
    val actionCards: StateFlow<List<DshActionCard>> = combine(current, backend.nativeExt) { chat, wire ->
        if (chat == null || backend.dshFocusToken(chat.id) == null) emptyList()
        else wire.objOrNull().array("actionCards").mapNotNull { item ->
            val card = item as? JsonObject ?: return@mapNotNull null
            val id = card.str("cardId") ?: return@mapNotNull null
            DshActionCard(id, card.int("turn") ?: 0, card.str("action").orEmpty(),
                card.str("title").orEmpty(), card.str("brief").orEmpty(),
                card["details"] as? JsonObject ?: JsonObject(emptyMap()), card.str("phase"))
                .takeUnless { it.isSettled }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _defaultPermissionPreset = MutableStateFlow("")
    val defaultPermissionPreset = _defaultPermissionPreset.asStateFlow()
    fun acceptPermissionSettings(rows: List<DshSettingsNamespace>) {
        val permission = rows.firstOrNull { it.ns == "permission" } ?: return
        _defaultPermissionPreset.value = permission.user.str("defaultPreset").orEmpty()
    }

    suspend fun setDefaultPermissionPreset(preset: String): Result<Unit> = withSettingsOwner("extensions", false) { call ->
        val value = preset.trim()
        val before = DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe", JsonObject(emptyMap())))
            .firstOrNull { it.ns == "permission" } ?: throw IllegalStateException("DSH permission settings unavailable")
        check(before.writable) { "DSH permission settings are read-only" }
        val revision = checkNotNull(before.revision)
        val op = if (value.isBlank()) DshSettingsOp.Unset(listOf("defaultPreset"))
            else DshSettingsOp.Set(listOf("defaultPreset"), JsonPrimitive(value))
        val receipt = call("settings_mutate", buildJsonObject {
            put("ns", "permission")
            put("expectedRevision", revision)
            put("ops", buildJsonArray { add(op.toJson()) })
        })
        val after = checkNotNull(DshExtensionsProtocol.decodeSettingsNamespace(receipt))
        check(after.ns == "permission" && after.revision != null) { "DSH permission setting unconfirmed" }
        val user = after.user
        check(if (value.isBlank()) user != null && user["defaultPreset"] == null
            else after.value.str("defaultPreset") == value) { "DSH permission setting unconfirmed" }
        _defaultPermissionPreset.value = value
    }

    val agentTeamState: StateFlow<DshAgentTeamState?> = combine(current, backend.nativeExt) { chat, wire ->
        val team = wire.objOrNull()?.get("agentTeam") as? JsonObject
        if (chat == null || backend.dshFocusToken(chat.id) == null || team == null) null
        else DshAgentTeamState(enabled = team.bool("enabled") == true, tasks = team.array("tasks").mapNotNull { item ->
            val task = item as? JsonObject ?: return@mapNotNull null
            val id = task.str("id") ?: return@mapNotNull null
            DshTeamTask(id = id, subject = task.str("subject") ?: id,
                description = task.str("description").orEmpty(), status = task.str("status") ?: "pending",
                owner = task.str("owner"), ready = task.bool("ready") != false)
        })
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)
    val queue = backend.queuedMessages

    fun runtimeOf(id: String): String? = backend.currentConversation.value?.takeIf {
        it.id == id && backend.dshFocusToken(id) != null
    }?.let { backend.nativeExt.value.obj("dshOwner").str("runtimeId") }

    private fun key(id: String) = SessionKey(profile(), ProviderId.DSH, id)
    private fun header(id: String?) = id?.let { mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to it) }.orEmpty()
    private fun currentId() = backend.currentConversation.value?.id?.takeIf { backend.dshFocusToken(it) != null }
    private fun error(message: String?) { if (message != null) backend.reportDshFailure(message) }
    private fun Throwable.rethrowCancellation() { if (this is CancellationException) throw this }

    internal suspend fun <T> withSettingsOwner(
        settingsKey: String,
        localBridgeOnly: Boolean,
        run: suspend (DshSettingsCall) -> T,
    ): Result<T> = runCatching {
        check(!localBridgeOnly || !AuthPreferences.isRemoteEndpoint()) { "DSH settings require the local Bridge" }
        val boundProfile = profile()
        val selected = runtime()
        val remoteOrigin = remoteRoute?.identity()?.first
        val initialBridge = RustPublicServices.sharedBridgeScope()
        val instance = if (remoteOrigin != null) requireNotNull(remoteRoute).ensure()
            else warm(selected, false)
        val generation = LocalServerManager.rustHostConnection().generation
        fun current(): Boolean = (!localBridgeOnly || !AuthPreferences.isRemoteEndpoint()) && profile() == boundProfile &&
            remoteRoute?.identity()?.first == remoteOrigin &&
            (if (remoteOrigin == null) runtime() == selected else remoteRoute?.instance() == instance) &&
            LocalServerManager.rustHostConnection().generation == generation &&
            RustPublicServices.sharedBridgeScope() == initialBridge
        check(current()) { "DSH settings connection changed" }
        val nativeGeneration=if(settingsKey=="extensions"){
            val receipt=client.nativeAction(SessionKey(boundProfile,ProviderId.DSH,settingsKey),"settings_owner",buildJsonObject{},extraHeaders=header(instance),mayDispatch=::current).getOrThrow() as JsonObject
            checkNotNull(receipt.str("generation"))
        }else null
        run { action, params ->
            check(current()) { "DSH settings connection changed" }
            val result = client.nativeAction(
                SessionKey(boundProfile, ProviderId.DSH, settingsKey),
                action, nativeGeneration?.let{JsonObject(params+("generation" to JsonPrimitive(it)))}?:params, extraHeaders = header(instance), mayDispatch = ::current,
            ).getOrThrow()
            check(current()) { "DSH settings connection changed" }
            result
        }
    }.onFailure { it.rethrowCancellation() }

    internal suspend fun accountAccess(allowWake:Boolean):DshAccountAccess? {
        val boundProfile=profile();val selected=runtime();val direct=remoteRoute?.identity()?.first
        val localBridge = !AuthPreferences.isRemoteEndpoint()
        if (!allowWake && localBridge && LocalServerManager.rustHostConnection().generation == null) return null
        val initialRoute=RustPublicServices.sharedBridgeScope()
        val instance = when {
            direct != null && allowWake -> checkNotNull(remoteRoute).ensure()
            direct != null -> remoteRoute?.instance() ?: return null
            allowWake -> warm(selected, true)
            else -> selected
        }
        check(initialRoute==RustPublicServices.sharedBridgeScope()){ "DSH account connection changed" }
        check(profile()==boundProfile&&direct==remoteRoute?.identity()?.first&&(direct!=null||runtime()==selected)){"DSH account owner changed"}
        val route=RustPublicServices.sharedBridgeScope();val hostGeneration=LocalServerManager.rustHostConnection().generation
        val bridge=AgclioV2ServicesClient.forPinnedSharedBridge();val headers=header(instance)
        val runtimeId=selected.takeIf{direct==null}
        fun scopeCurrent()=profile()==boundProfile&&direct==remoteRoute?.identity()?.first&&route==RustPublicServices.sharedBridgeScope()&&hostGeneration==LocalServerManager.rustHostConnection().generation&&
            (if(direct==null)runtime()==selected else remoteRoute?.instance()==instance)
        val accountReceipt = bridge.providerAuthAction(
            ProviderId.DSH, "account_snapshot", profile = boundProfile, runtimeId = runtimeId,
            extraHeaders = headers, mayDispatch = ::scopeCurrent, allowHostWake = allowWake,
        ).getOrElse { failure ->
            if (!allowWake && (failure as? BridgeApiException)?.httpStatus == 503) return null
            throw failure
        } as JsonObject
        val generation = checkNotNull(accountReceipt.str("generation")?.takeIf(String::isNotBlank))
        check(scopeCurrent()) { "DSH account owner changed" }
        val invalidated = java.util.concurrent.atomic.AtomicBoolean(false)
        return object : DshAccountAccess {
            override val identity = listOf(boundProfile, runtimeId.orEmpty(), instance.orEmpty(), generation, hostGeneration.toString()).joinToString("|")
            override val snapshot = DshProtocol.decodeAccountView(checkNotNull(accountReceipt["view"]))
            // This lease comes from Rust's scoped account receipt. A UI-side
            // process/port cache is not evidence for or against this owner.
            override fun current() = !invalidated.get() && scopeCurrent()
            private suspend fun native(action: String, params: JsonObject = JsonObject(emptyMap())): JsonElement {
                check(current()) { "DSH account owner changed" }
                return bridge.providerAuthAction(
                    ProviderId.DSH, action, JsonObject(params + ("generation" to JsonPrimitive(generation))),
                    boundProfile, runtimeId, headers, mayDispatch = { current() }, allowHostWake = false,
                ).onFailure { failure ->
                    if ((failure as? BridgeApiException)?.httpStatus in setOf(409, 503)) invalidated.set(true)
                }.getOrThrow()
            }
            override suspend fun getAccountState()=DshProtocol.decodeAccountView(native("account_state"))
            override fun watchAccount()=nativeAuthMessages(ProviderId.DSH,"account-watch",boundProfile,runtimeId,extraHeaders=headers,mayDispatch={current()}).map{frame->
                if(frame.str("generation")!=generation) invalidated.set(true)
                check(current()){"DSH account owner changed"}
                if(frame.str("type")=="error")throw DshRemoteException(frame.str("code").orEmpty(),frame.str("message").orEmpty())
                check(frame.str("type")=="account");DshProtocol.decodeAccountView(checkNotNull(frame["view"]))
            }
            override suspend fun startSignIn() = DshProtocol.decodeAccountView(native("account_start_sign_in"))
            override suspend fun cancelSignIn(id:String)=DshProtocol.decodeAccountView(native("account_cancel_sign_in",buildJsonObject{put("attemptId",id)}))
            override suspend fun signOut()=DshProtocol.decodeAccountView(native("account_sign_out"))
            override suspend fun getAccountProfile()=DshProtocol.decodeAccountProfile(native("account_profile"))
            override suspend fun getAccountBalance()=DshProtocol.decodeAccountBalance(native("account_balance"))
            override suspend fun setProviderKey(apiKey:String,ref:String){native("set_api_key",buildJsonObject{put("apiKey",apiKey);put("ref",ref)})}
            override suspend fun clearProviderKey(ref:String){native("clear_api_key",buildJsonObject{put("ref",ref)})}
            override suspend fun initializeDefaultModel(){native("initialize_default_model")}
        }
    }
    internal fun connectorAccounts():Flow<List<com.agclio.protocol.dsh.DshConnectorAccount>> = nativeSettingsEvents("connector-watch","connector").map(DshExtensionsProtocol::decodeConnectorAccounts)
    internal fun mcpEvents():Flow<List<com.agclio.protocol.dsh.DshMcpServerView>> = nativeSettingsEvents("mcp-watch","mcp").map(DshExtensionsProtocol::decodeMcpServerViews)
    private fun nativeSettingsEvents(action:String,frameType:String):Flow<JsonElement> = flow {
        val boundProfile=profile();val selected=runtime();val direct=remoteRoute?.identity()?.first
        val initialRoute=RustPublicServices.sharedBridgeScope()
        withSettingsOwner("extensions",false){call->
            val generation=checkNotNull((call("settings_owner",buildJsonObject{}) as? JsonObject).str("generation"))
            val instance=if(direct!=null)remoteRoute?.instance() else selected
            val bridgeGeneration=LocalServerManager.rustHostConnection().generation
            fun current()=boundProfile==profile()&&direct==remoteRoute?.identity()?.first&&initialRoute==RustPublicServices.sharedBridgeScope()&&bridgeGeneration==LocalServerManager.rustHostConnection().generation&&(if(direct==null)selected==runtime() else instance!=null&&instance==remoteRoute?.instance())
            check(current()){"DSH connector owner changed"}
            nativeAuthMessages(ProviderId.DSH,action,boundProfile,selected.takeIf{direct==null},extraHeaders=header(instance),mayDispatch=::current,providerEvents=action=="mcp-watch").collect{frame->
                check(current()&&frame.str("generation")==generation){"DSH connector owner changed"}
                if(frame.str("type")=="error")throw DshRemoteException(frame.str("code").orEmpty(),frame.str("message").orEmpty())
                check(frame.str("type")==frameType);emit(checkNotNull(frame["view"]))
            }
        }.getOrThrow()
    }
    suspend fun warmChat() { warm(runtime(), false) }
    fun retry() { currentId()?.let(backend::selectConversation) ?: refresh() }

    fun refresh(userInitiated: Boolean = false, stillRequested: () -> Boolean = { true },
        onFailure: (String?) -> Unit = {}) = scope.launch {
        if (!stillRequested() || (!userInitiated && _refreshing.value)) return@launch
        val oldProfile = profile()
        val selected = runtime()
        val remoteIdentity = remoteRoute?.identity()?.first
        refreshGate.withLock {
            if (!stillRequested() || oldProfile != profile() || remoteIdentity != remoteRoute?.identity()?.first ||
                selected != runtime()) return@launch
            _refreshing.value = true
            val previous = current.value?.id?.takeUnless(backend::isDraft)
            try {
                val target = warm(selected, userInitiated)
                if (!stillRequested() || oldProfile != profile() || remoteIdentity != remoteRoute?.identity()?.first ||
                    (if (remoteIdentity != null) target != runtime() else selected != runtime())) return@launch
                coroutineScope {
                    val controlReply=async { backend.readProviderControls(runtimeId=selected.takeIf{remoteIdentity==null},headers=header(target)) }
                    val controls=controlReply.await().mapCatching{val err=it.catalogError;if(!err.isNullOrBlank()&&it.catalog.configOptions.isEmpty())error(err);it.catalog.configOptions.associateBy{option->option.id}}
                    val nextCatalog=controlReply.await().mapCatching { reply ->
                        val err=reply.catalogError
                        if(!err.isNullOrBlank()&&reply.catalog.configOptions.isEmpty())error(err)
                        projectModelDirectory(reply)
                    }
                    val nextPermissions=controls.mapCatching{ opts -> checkNotNull(opts["permissionPreset"]) { "DSH permission directory unavailable" }.choices.mapNotNull{raw->val row=raw.objOrNull();val id=row.str("id")?:return@mapNotNull null;DshPermissionPreset(id,controlLabel(row?.get("localizedLabel"))?:row.str("label")?:id,controlLabel(row?.get("description")).orEmpty())} }
                    val nextAgents=controls.mapCatching{ opts -> checkNotNull(opts["agentPreset"]) { "DSH agent directory unavailable" }.choices.mapNotNull{raw->val row=raw.objOrNull();val id=row.str("id")?:return@mapNotNull null;DshAgentPreset(id,controlLabel(row?.get("localizedLabel"))?:row.str("label")?:id,controlLabel(row?.get("description")).orEmpty(),row.bool("isDefault")==true)} }
                    if (!stillRequested() || oldProfile != profile() || remoteIdentity != remoteRoute?.identity()?.first ||
                        (if (remoteIdentity != null) target != runtime() else selected != runtime())) return@coroutineScope
                    nextCatalog.onSuccess { catalog.value = it }.onFailure { it.rethrowCancellation(); error(it.message); onFailure(it.message) }
                    nextPermissions.onSuccess { permissions.value = it }.onFailure { it.rethrowCancellation() }
                    nextAgents.onSuccess { agents.value = it }.onFailure { it.rethrowCancellation() }
                }
                if (!stillRequested()) return@launch
                backend.refreshSessions()
                if (remoteIdentity != null && previous != null && current.value?.id == previous &&
                    (selected != target || backend.dshFocusToken(previous) == null)) {
                    backend.selectConversation(previous)
                } else refreshCommands()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (stillRequested() && oldProfile == profile() && remoteIdentity == remoteRoute?.identity()?.first &&
                    (remoteIdentity != null || selected == runtime())) {
                    error(failure.message)
                    onFailure(failure.message)
                }
            } finally {
                _refreshing.value = false
            }
        }
    }

    fun binding(conversationId: String?, modelId: String): AgentControlBinding? {
        val chat = backend.currentConversation.value?.takeIf {
            it.agent == com.agclio.domain.model.AgentKind.DSH && it.acpProvider == null && !it.readOnly && !backend.isDraft(it.id)
        } ?: return null
        if (conversationId != null && chat.id != conversationId) return null
        val owner = backend.dshFocusToken(chat.id) ?: return null
        return AgentControlBinding(owner, AgentControlScope.SESSION, chat.id, chat.sessionId, null, modelId)
    }

    fun options(
        modelId: String,
        permissionLabel: (DshPermissionPreset) -> String,
        permissionTitle: (Boolean) -> String,
    ): Flow<List<AgentControl>> = combine(
        combine(catalog, permissions, agents, ::Triple),
        backend.nativeExt, current,
    ) { (catalog, presets, agents), wire, chat ->
        // Draft controls belong to the shared Rust catalog and first-send receipt path.
        if (chat == null || backend.isDraft(chat.id)) return@combine emptyList()
        val selected = wire.obj("modelSelection").obj("next")
        val effort = selected.str("reasoningEffort")
        val currentPermission = wire.obj("permissions").str("currentValue")
        val currentAgent = wire.obj("agentPreset").str("id")
            ?: wire.obj("agentPreset").str("currentValue") ?: wire.objOrNull()?.str("agentPreset")
        val plan = wire.obj("plan").bool("active")
        val spec = catalog.providers.asSequence().flatMap { it.models.asSequence() }
            .firstOrNull { it.compositeId == modelId.ifBlank { catalog.defaultSelection?.compositeId.orEmpty() } }
        buildList {
            if (spec != null && spec.reasoningEfforts.size > 1) add(AgentControl(
                id = "reasoning", label = "推理", category = "thought_level", selectedId = effort,
                choices = spec.reasoningEfforts.map { effort -> AgentControlChoice(effort, when (effort.lowercase()) {
                    "off" -> "关闭"
                    "low" -> "低"
                    "medium" -> "中"
                    "high" -> "高"
                    "xhigh" -> "超高"
                    "max" -> "最大"
                    else -> effort.replaceFirstChar { it.uppercase() }
                }) },
            ))
            if (presets.isNotEmpty()) add(AgentControl(
                id = "permission_preset",
                label = permissionTitle(currentPermission.isNullOrBlank()),
                category = "permission", confirmedWrite = true,
                selectedId = currentPermission?.takeIf { id -> presets.any { it.id == id } },
                choices = presets.map { AgentControlChoice(it.id, permissionLabel(it), it.description.orEmpty()) },
            ))
            if (plan != null) add(AgentControl(
                id = "plan_mode", label = "Mode", category = "mode",
                selectedId = if (plan) "plan" else "execute",
                choices = listOf(AgentControlChoice("execute", "Execute"), AgentControlChoice("plan", "Plan")),
            ))
            if (wire.objOrNull()?.bool("agentPresetSelectable") != false) {
                dshAgentPresetControl(agents, currentAgent.orEmpty(), null, draft = false)?.let(::add)
            }
        }
    }

    fun write(request: AgentControlRequest, completed: (AgentControlWriteState) -> Unit = {}) {
        val options = when (request.optionId) {
            "plan_mode" -> {
                val on = when (request.choiceId) {
                    "plan" -> true
                    "execute" -> false
                    else -> return completed(AgentControlWriteState.Rejected())
                }
                buildJsonObject { put("planMode", on) }
            }
            "reasoning" -> buildJsonObject {
                put("reasoningEffort", request.choiceId)
                put("expectedModel", request.binding.modelId)
            }
            "permission_preset" -> buildJsonObject { put("permissionPreset", request.choiceId) }
            "agent_preset" -> buildJsonObject { put("agentPreset", request.choiceId) }
            else -> return completed(AgentControlWriteState.Rejected())
        }
        val target = request.binding
        val nativeOwner = backend.nativeExt.value.obj("dshOwner")
        fun current() = binding(target.conversationId, target.modelId) == target &&
            backend.nativeExt.value.obj("dshOwner") == nativeOwner &&
            (request.optionId != "reasoning" ||
                (target.modelId.isNotBlank() && backend.selectedModelId.value == target.modelId))
        if (!current()) return completed(AgentControlWriteState.Rejected())
        val id = target.conversationId ?: return completed(AgentControlWriteState.Rejected())
        scope.launch {
            if (!current()) return@launch completed(AgentControlWriteState.Rejected())
            client.setConfig(key(id), wireConfig(nativeOwner, options), extraHeaders = header(runtime()), mayDispatch = ::current).fold(
                onSuccess = { completed(if (current()) AgentControlWriteState.Accepted else AgentControlWriteState.Rejected()) },
                onFailure = { it.rethrowCancellation(); if (current()) error(it.message); completed(AgentControlWriteState.Rejected(it.message)) },
            )
        }
    }

    fun respond(eventId: String, allow: Boolean, preset: String? = null) {
        val id = currentId() ?: return
        val pending = backend.pendingApprovals.value.firstOrNull { it.requestId == eventId && it.kind == "dsh_permission" } ?: return
        val owner = backend.dshFocusToken() ?: return
        val nativeOwner = backend.nativeExt.value.obj("dshOwner")
        backend.respondCurrentApproval(
            id, pending,
            result = buildJsonObject { put("decision", if (allow) "allowed-once" else "rejected") },
            onAccepted = {
                if (allow && preset != null) scope.launch {
                    if (backend.dshFocusToken() === owner && backend.nativeExt.value.obj("dshOwner") == nativeOwner) {
                        client.setConfig(key(id), wireConfig(nativeOwner, buildJsonObject { put("permissionPreset", preset) }), extraHeaders = header(runtime()))
                            .onFailure { it.rethrowCancellation(); if (backend.dshFocusToken() === owner) error(it.message) }
                    }
                }
            },
            onFailure = ::error,
        )
    }

    fun answer(question: DshUserQuestionRequest, answers: List<DshQuestionAnswer>?) {
        val id = currentId()?.takeIf { it == question.sessionId } ?: return
        val nativePending = backend.pendingRequests.value.firstOrNull {
            it.requestId == question.eventId && backend.ownsPendingApproval(id, it)
        } ?: return
        if (nativePending.kind == "dsh_continued_question" && answers == null) return // No native dismiss operation.
        val result = answers?.let { buildJsonObject { put("answers", JsonArray(it.map(DshQuestionAnswer::toJson))) } }
        val rejection = if (answers == null) buildJsonObject { put("message", "declined") } else null
        backend.respondCurrentApproval(id, nativePending, result = result, error = rejection, onFailure = ::error)
    }

    fun regenerate(messageId: String) {
        val id = currentId() ?: return
        scope.launch {
            val owner = backend.dshFocusToken(id) ?: return@launch
            client.nativeAction(key(id), "regenerate_message", buildJsonObject { put("messageId", messageId) }, extraHeaders = header(runtime()))
                .onSuccess { result ->
                    if (backend.dshFocusToken(id) === owner) (result as? JsonObject).str("conversationId")?.let { fork ->
                        backend.refreshSessions(); backend.selectConversation(fork)
                    }
                }.onFailure { it.rethrowCancellation(); if (backend.dshFocusToken(id) === owner) error(it.message) }
        }
    }

    fun editMessage(id: String, messageId: String, onForked: (DshMessageEditFork) -> Unit) {
        val owner = backend.dshFocusToken(id) ?: return
        scope.launch {
            client.nativeAction(key(id), "fork_edit_message", buildJsonObject { put("messageId", messageId) }, extraHeaders = header(runtime()))
                .onSuccess { result ->
                    if (backend.dshFocusToken(id) === owner) {
                        val data = result as? JsonObject
                        val nativeId = data.str("conversationId")
                        val text = data.str("text")
                        if (!nativeId.isNullOrBlank() && text != null) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            if (backend.dshFocusToken(id) === owner) onForked(DshMessageEditFork(nativeId, text))
                        }
                    }
                }.onFailure { it.rethrowCancellation(); if (backend.dshFocusToken(id) === owner) error(it.message) }
        }
    }

    fun action(name: String, params: JsonObject = JsonObject(emptyMap())) {
        val id = currentId() ?: return
        backend.dispatchNativeAction(id, name, params)
    }

    suspend fun actOnCard(cardId: String, verb: String, payload: JsonObject?): Result<Unit> = withFocusedNative { call ->
        call("action_card", buildJsonObject {
            put("cardId", cardId)
            put("verb", verb)
            payload?.let { put("payload", it) }
        })
        Unit
    }

    fun resumeQueue(conversationId: String) {
        if (currentId() != conversationId) return
        backend.dispatchNativeAction(conversationId, "resume_queue", JsonObject(emptyMap()))
    }

    fun queueAction(itemId: String, remove: Boolean) {
        if (queue.value.none { it.id == itemId && (if (remove) it.canDelete else it.canSendNow) }) return
        action("update_queue", buildJsonObject {
            put("itemId", itemId)
            put("action", buildJsonObject { put("kind", if (remove) "remove" else "steer") })
        })
    }

    /** One native owner and UI focus for the entire read/mutation. No legacy mux fallback. */
    private suspend fun <T> withFocusedNative(
        block: suspend (DshSettingsCall) -> T,
    ): Result<T> = runCatching {
        val id = currentId() ?: throw IllegalStateException("No active DSH session")
        val focus = checkNotNull(backend.dshFocusToken(id))
        val boundProfile = profile()
        val selected = runtime()
        val owner = backend.nativeExt.value.obj("dshOwner")
        val generation = checkNotNull(owner.str("generation")) { "DSH session owner unavailable" }
        val runtimeId = owner.str("runtimeId")
        val instance = if (owner.str("kind") == "direct") generation else runtimeId
        checkNotNull(instance) { "DSH session owner unavailable" }
        val route = RustPublicServices.sharedBridgeScope()
        val host = LocalServerManager.rustHostConnection().generation
        fun current() = backend.dshFocusToken(id) === focus && profile() == boundProfile &&
            selected == runtime() && backend.nativeExt.value.obj("dshOwner") == owner &&
            RustPublicServices.sharedBridgeScope() == route && LocalServerManager.rustHostConnection().generation == host
        val key = SessionKey(boundProfile, ProviderId.DSH, id)
        block { action, params ->
            check(current()) { "DSH session changed" }
            val result = client.nativeAction(key, action, JsonObject(params + ("generation" to JsonPrimitive(generation))),
                extraHeaders = header(instance), mayDispatch = ::current, runtimeId = runtimeId,
                prepareHostTransport = false).getOrThrow()
            check(current()) { "DSH session changed" }
            result
        }
    }.onFailure { it.rethrowCancellation() }

    suspend fun refreshGoal(): Result<DshGoalState?> = withFocusedNative { call ->
        DshExtensionsProtocol.decodeGoalState(call("goal_get", JsonObject(emptyMap())))
    }

    suspend fun goalAction(action: String, objective: String? = null): Result<DshGoalState?> = withFocusedNative { call ->
        val goal = DshExtensionsProtocol.decodeGoalState(backend.nativeExt.value.objOrNull()?.get("goal"))
            ?: DshExtensionsProtocol.decodeGoalState(call("goal_get", JsonObject(emptyMap())))
            ?: throw IllegalStateException("No active DSH goal")
        val receipt = call(action, buildJsonObject {
            put("id", goal.id)
            put("revision", goal.revision)
            objective?.let { put("objective", it) }
        })
        DshExtensionsProtocol.decodeGoalState(receipt)
    }

    suspend fun killJob(jobId: String): Result<String> = withFocusedNative { call ->
        val reply = call("job_kill", buildJsonObject { put("jobId", jobId) })
        (reply as? JsonObject).str("outcome") ?: throw IllegalStateException("DSH job termination was not confirmed")
    }

    suspend fun setAgentTeamEnabled(enabled: Boolean): Result<Unit> = withFocusedNative { call ->
        call("agent_team_set_enabled", buildJsonObject { put("enabled", enabled) })
        Unit
    }

    suspend fun sessionRefCandidates(query: String): Result<List<DshSessionRefCandidate>> = withFocusedNative { call ->
        DshExtensionsProtocol.decodeSessionRefCandidates(call("session_ref_candidates", buildJsonObject { put("query", query) }))
    }

    /** A history row belongs to a catalog, not necessarily the focused session. Rust
     * verifies it still exists at this exact native endpoint before marking it. */
    suspend fun markSessionUnread(id: String): Result<Unit> = runCatching {
        val boundProfile = profile()
        val selected = runtime()
        val isDirect = remoteRoute?.configured() == true
        val route = RustPublicServices.sharedBridgeScope()
        val host = LocalServerManager.rustHostConnection().generation
        val remote = remoteRoute?.identity()?.first
        fun current() = backend.ownsKnownSession(id) && profile() == boundProfile && runtime() == selected &&
            remoteRoute?.identity()?.first == remote && RustPublicServices.sharedBridgeScope() == route &&
            LocalServerManager.rustHostConnection().generation == host
        check(current()) { "DSH session catalog changed" }
        val runtimeId = selected.takeUnless { isDirect }
        val receipt = client.nativeAction(SessionKey(boundProfile, ProviderId.DSH, "settings"), "settings_owner",
            extraHeaders = header(selected), mayDispatch = ::current, runtimeId = runtimeId,
            prepareHostTransport = false).getOrThrow() as? JsonObject
        val generation = checkNotNull(receipt.str("generation"))
        check(current()) { "DSH session catalog changed" }
        client.nativeAction(SessionKey(boundProfile, ProviderId.DSH, id), "session_mark_unread",
            buildJsonObject { put("generation", generation) }, extraHeaders = header(selected),
            mayDispatch = ::current, runtimeId = runtimeId, prepareHostTransport = false).getOrThrow()
        check(current()) { "DSH session catalog changed" }
        backend.refreshSessions()
        Unit
    }.onFailure { it.rethrowCancellation() }

    private fun projectModelDirectory(reply: com.agclio.data.session.ProviderControlCatalogResponse): DshModelCatalog {
        reply.catalog.nativeExt.objOrNull()?.get("dshModelCatalog")?.takeUnless { it is JsonNull }?.let {
            return DshProtocol.decodeModelCatalog(it)
        }
        // Cached/older bridges already expose the normalized common choices. No native wire parsing here.
        val opts = reply.catalog.configOptions.associateBy { it.id }
        return run {
            val model=checkNotNull(opts["model"]) { "DSH model catalog missing" }
            val all=model.choices.mapNotNull { raw -> val row=raw.objOrNull();val provider=row.str("provider")?:return@mapNotNull null;val id=row.str("modelId")?:return@mapNotNull null;DshModelSpec(provider,row.str("providerLabel")?:provider,id,row.str("label")?:id,row.int("contextWindow"),row.int("maxOutputTokens"),row.array("reasoningEfforts").mapNotNull{it.objOrNull().str("id")},row.str("defaultReasoningEffort"),row.bool("supportsImages")) }
            val providers=all.groupBy{it.providerId}.map{(id,models)->DshProviderCatalog(id,models.first().providerName,true,models)}
            val selectedModel=(model.value as? JsonPrimitive)?.contentOrNull?.let{cid->all.firstOrNull{it.compositeId==cid}}?.let{modelSpec->DshModelSelection(modelSpec.providerId,modelSpec.modelId,(opts["reasoningEffort"]?.value as? JsonPrimitive)?.contentOrNull)}
            DshModelCatalog(providers,selectedModel)
        }
    }

    suspend fun refreshModelCatalog(): Result<DshModelCatalog> = runCatching {
        val boundProfile = profile()
        val selected = runtime()
        val remoteOrigin = remoteRoute?.identity()?.first
        val route = RustPublicServices.sharedBridgeScope()
        val instance = if (remoteOrigin != null) requireNotNull(remoteRoute).ensure() else warm(selected, false)
        val generation = LocalServerManager.rustHostConnection().generation
        fun current() = profile() == boundProfile && remoteRoute?.identity()?.first == remoteOrigin &&
            (if (remoteOrigin == null) runtime() == selected else remoteRoute?.instance() == instance) &&
            LocalServerManager.rustHostConnection().generation == generation &&
            RustPublicServices.sharedBridgeScope() == route
        check(current()) { "DSH model catalog owner changed" }
        val reply = backend.readProviderControls(runtimeId=selected.takeIf { remoteOrigin == null },
            headers=header(instance), allowWake=false, refresh=true).getOrThrow()
        check(current()) { "DSH model catalog owner changed" }
        val err=reply.catalogError
        if (!err.isNullOrBlank() && reply.catalog.configOptions.isEmpty()) error(err)
        projectModelDirectory(reply).also { catalog.value = it }
    }.onFailure { it.rethrowCancellation() }

    fun refreshCommands() {
        val id = currentId() ?: return
        val owner = backend.dshFocusToken() ?: return
        scope.launch {
            client.nativeAction(key(id), "list_commands", extraHeaders = header(runtime())).onSuccess { result ->
                if (backend.dshFocusToken() !== owner) return@onSuccess
                _commands.value = DshExtensionsProtocol.decodeCommands(result).map {
                    SlashCommandItem(name = it.name, command = "/"+it.name, description = it.description, type = "command", argumentHint = it.inputHint.orEmpty())
                }
            }.onFailure { it.rethrowCancellation() }
        }
    }

    suspend fun loadMessages(id: String): List<ChatMessage> {
        val scopeProfile = profile()
        return client.snapshot(key(id), extraHeaders = header(runtime())).getOrNull()?.takeIf {
            it.key.profile == scopeProfile && profile() == scopeProfile &&
                (remoteRoute?.configured() != true || it.nativeExt.obj("dshOwner").str("generation") == remoteRoute?.instance())
        }
            ?.messages?.map { it.toChatMessage(id) }.orEmpty()
    }
}

internal typealias DshSettingsCall = suspend (String, JsonObject) -> JsonElement

internal fun DshBackendService.settingsOwner(localBridgeOnly: Boolean): DshNativeChat? =
    nativeSettingsOwner.takeIf {
        (!localBridgeOnly || !AuthPreferences.isRemoteEndpoint()) &&
            (preferences.remoteBaseUrl.value.isBlank() || it.remoteRoute?.configured() == true)
    }

internal suspend fun <T> DshBackendService.withSettingsCall(
    settingsKey: String,
    write: Boolean = false,
    localBridgeOnly: Boolean = false,
    block: suspend (DshSettingsCall) -> T,
): Result<T> = settingsOwner(localBridgeOnly)?.withSettingsOwner(settingsKey, localBridgeOnly, block)
    ?: Result.failure(IllegalStateException("DSH 尚未连接"))

private fun wireConfig(owner: JsonObject?, options: JsonObject) = buildJsonObject {
    options.forEach { (name, value) -> put(name, value) }
    if (owner.str("kind") != "direct") {
        owner.str("runtimeId")?.let { put("runtimeId", it) }
        owner.str("generation")?.let { put("generation", it) }
    }
}

private fun JsonElement?.objOrNull(): JsonObject? = this as? JsonObject
private fun JsonElement?.obj(key: String): JsonObject? = (this as? JsonObject)?.get(key) as? JsonObject
private fun JsonObject?.orEmptyObject(): JsonObject = this ?: JsonObject(emptyMap())
private fun JsonObject?.array(key: String): List<JsonElement> = (this?.get(key) as? JsonArray).orEmpty()
private fun JsonObject?.bool(key: String): Boolean? = (this?.get(key) as? JsonPrimitive)?.booleanOrNull
private fun JsonObject?.str(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject?.int(key:String):Int?=(this?.get(key) as? JsonPrimitive)?.intOrNull
private fun controlLabel(value:JsonElement?):String?=when(value){is JsonPrimitive->value.contentOrNull;is JsonObject->value.str("zh")?:value.str("zh-CN")?:value.str("en")?:value.values.firstNotNullOfOrNull{(it as? JsonPrimitive)?.contentOrNull};else->null}
