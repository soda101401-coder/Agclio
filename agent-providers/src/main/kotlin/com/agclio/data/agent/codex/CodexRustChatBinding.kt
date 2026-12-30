package com.agclio.data.agent.codex

import com.agclio.data.context.DotSessionProfileRegistry
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RustCodexRuntime
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.agent.team.NativeTeamRuntime
import com.agclio.data.agent.team.TeamNativeOwner
import com.agclio.data.agent.team.TeamDeliveryMode
import com.agclio.data.agent.team.TeamRuntimeBinding
import com.agclio.data.agent.team.teamWorkspace
import com.agclio.data.agent.AgentPreferences
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.io.IOException

/**
 * Supplies the existing on-device app-server binding to the shared v2 session gateway.
 * Commands, request IDs and event projection are owned by the Rust Codex driver.
 */
internal suspend fun CodexSessionFacade.prepareRustChatCommand(
    profile: String,
    command: String,
    id: String?,
    params: JsonObject,
): AgclioSessionClient.CodexCommandBinding? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val route = RustPublicServices.sharedBridgeScope()
    val focused = currentConversation.value?.takeIf {
        it.agent == AgentKind.CODEX && (id == null || it.id == id)
    }
    // Dot, cloud and ACP retain specialized owners.
    if (focused != null && (focused.acpProvider != null || focused.isCloud ||
            DotSessionProfileRegistry.resolve(focused) != null)) return null
    val thread = id ?: focused?.id?.takeIf(::isCodexDraftId)
    val projectedRuntime = thread?.takeUnless(::isCodexDraftId)?.let(rustBackend::sessionRuntimeId)
    if (command == "send") return codexSendIntent(profile, thread, focused, params, projectedRuntime, route)

    if (command == "create" || command == "resume") {
        return codexLaunchIntent(profile, command, thread, focused, params, projectedRuntime, route)
    }

    // Other legacy generic actions still retain their explicit bound runtime until
    // their individual native cold-read/mutation semantics are converged.
    val runtime = projectedRuntime ?: thread?.let(client::runtimeIdForThread)
    val receipt=rustBackend.providerAction("runtime/prepare",buildJsonObject{
        thread?.takeUnless(::isCodexDraftId)?.let{put("conversationId",it)}
    },runtimeId=runtime).getOrThrow() as? JsonObject ?: throw IOException("Codex runtime receipt missing")
    val ready=(receipt["runtimeId"] as? JsonPrimitive)?.contentOrNull ?: throw IOException("Codex runtime missing")
    val generation=(receipt["generation"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: throw IOException("Codex generation missing")
    check(runtime==null||runtime==ready){"Codex 原运行环境已切换"}
    val binding=RustCodexRuntime.withExistingBinding(application,ready){native->
        check(native.generation==generation && native.profile==profile){"Codex native generation changed"}; native
    }
    fun current() = !AuthPreferences.isRemoteEndpoint() && route == RustPublicServices.sharedBridgeScope() &&
        binding != null && RustCodexRuntime.isActiveBinding(application,binding)
    check(current()) {"Codex 会话已切换"}
    return AgclioSessionClient.CodexCommandBinding(generation,params,::current)
}

/** A focused native history row without a runtime owner may be reopened on
 * the user's selected runtime. This is launch intent, not a native owner.
 * The existing Rust thread/resume response establishes the actual generation. */
internal fun codexLaunchRuntimeIntent(
    recordedRuntime: String?, command: String, confirmedHistory: Boolean,
    selectedRuntime: () -> String,
): String? = recordedRuntime ?: if (command == "create" || (command == "resume" && confirmedHistory)) {
    selectedRuntime()
} else null

/** Creation and resume use exactly the same command as other frontends. Team
 * enrollment is a generic host actor, not a Codex process bind. The native
 * generation is learned only from the authoritative session response. */
private suspend fun CodexSessionFacade.codexLaunchIntent(
    profile: String, command: String, thread: String?, focused: com.agclio.domain.model.Conversation?,
    params: JsonObject, projectedRuntime: String?, route: String,
): AgclioSessionClient.CodexCommandBinding {
    val draft = thread?.takeIf(::isCodexDraftId)
    draft?.let(client::pinDraftRuntime)
    val creating = command == "create"
    val recordedRuntime = projectedRuntime ?: thread?.let(client::runtimeIdForThread)
    val confirmedHistory = command == "resume" && thread != null && focused?.id == thread &&
        rustBackend.historyCatalogSlice().let { slice ->
            slice.confirmed && slice.allowLocalProjection && slice.provider == ProviderId.CODEX &&
                slice.rows.any { row ->
                    row.id == thread && row.agent == AgentKind.CODEX && row.acpProvider == null && !row.isCloud
                }
        }
    val runtime = codexLaunchRuntimeIntent(recordedRuntime, command, confirmedHistory) {
        RuntimeEnvironments.current(application).id
    }
    val persistence = runtime?.let(RustPublicServices::memoryScope)
    val executorRevision = LinuxEnvironmentManager.executorChanges.value
    val bridge = java.util.concurrent.atomic.AtomicReference(LocalServerManager.rustHostConnection().generation)
    val revision = permissionSelectionRevision.get()
    val choice = focused?.id?.let(sessionPermissionChoices::get)
    val mode = choice?.mode ?: "inherit"
    fun permissionFailure(): String? = if (!creating) null else focused?.let {
        if (choice == null && requestedPermission.value != "inherit")
            application.getString(com.agclio.core.resources.R.string.composer_codex_scope)
        else permissionDispatchError(it.id, mode, choice?.scope, revision)
    }
    fun current(): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || AgentPersistentStorage.activeProfile(application) != profile ||
            RustPublicServices.sharedBridgeScope() != route ||
            LinuxEnvironmentManager.executorChanges.value != executorRevision ||
            (runtime != null && RustPublicServices.memoryScope(runtime) != persistence) ||
            (focused != null && (currentConversation.value?.id != focused.id || permissionFailure() != null))) return false
        val active = LocalServerManager.rustHostConnection().generation
        if (active != null) bridge.compareAndSet(null, active)
        return bridge.get() == active
    }
    if (!current()) throw IOException(permissionFailure() ?: "Codex 会话已切换，请重新操作。")

    val mapped = params.toMutableMap()
    var creationTier: CodexSessionFacade.NativeServiceTierChoice? = null
    if (creating) {
        val target = runtime?.let { RuntimeEnvironments.byId(application,it) }
            ?: throw IOException("无法确认 Codex 运行环境。")
        mapped["cwd"] = JsonPrimitive(RustCodexRuntime.workingDirectory(application,target,
            (params["cwd"] as? JsonPrimitive)?.contentOrNull))
        val model = (params["model"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
            ?: focused?.let { _selectedModelId.value.takeIf(String::isNotBlank) }
        model?.let { mapped.putIfAbsent("model",JsonPrimitive(it)) }
        if (mode != "inherit") {
            mapped["permissionMode"] = JsonPrimitive(mode)
            mapped["agclioControlOwner"] = JsonPrimitive(choice?.scope?.generation
                ?: throw IOException("Codex 权限作用域已改变，请重新确认。"))
        }
        mapped.putIfAbsent("serviceName",JsonPrimitive("Agclio"))
        if (focused?.readOnly != true && com.agclio.data.automation.AndroidAutomation.phoneControlReady()) {
            mapped["agclioPhone"] = JsonPrimitive(true)
        }
        creationTier = focused?.let { conv -> nativeServiceTierChoice.value?.takeIf { staged ->
            staged.modelId == model && staged.scope.matches(conv.id,sessionControlsKey(conv.id)?.owner,conv.workspaceUri,conv.workingDirectory) &&
                model?.let { nativeServiceTiers.value[it] }.orEmpty().any { it.id == staged.tierId }
        } }
        creationTier?.let { mapped.putIfAbsent("serviceTier",JsonPrimitive(it.tierId)) }
    }

    val completeTeam = focused?.takeIf { current() }?.let { conv ->
        prepareTeamRoot(conv, profile, runtime, mapped, ::current)
    }
    return AgclioSessionClient.CodexCommandBinding(null,JsonObject(mapped),::current,
        runtimeId=runtime, finishTeamEnrollment=completeTeam,
        onCreatedReceipt = receipt@{ snapshot ->
            if (draft == null) return@receipt
            val threadId = ((snapshot["key"] as? JsonObject)?.get("conversationId") as? JsonPrimitive)?.contentOrNull
                ?: return@receipt
            // UI has not yet applied the new snapshot, so its sessionRuntimeId
            // cannot be the authority for promoting a scoped draft control.
            val owner = (snapshot["nativeExt"] as? JsonObject)?.get("codexOwner") as? JsonObject
            val ownerRuntime = (owner?.get("runtimeId") as? JsonPrimitive)?.contentOrNull
            val generation = (owner?.get("generation") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            val confirmed = ownerRuntime?.takeIf { runtime == null || runtime == it }?.let {
                RustCodexRuntime.existingBinding(application,it)
            }?.takeIf { generation != null && it.generation == generation && it.profile == profile }
            try {
                creationTier?.let { chosen -> if (mapped["serviceTier"] == JsonPrimitive(chosen.tierId)) _nativeServiceTierChoice.compareAndSet(chosen,null) }
                if (confirmed != null) {
                    promotePreparedCodexControls(draft,threadId,confirmed.bindingId)
                    sessionPermissionChoices.remove(draft)?.let {
                        sessionPermissionChoices[threadId] = it.copy(scope = it.scope.copy(conversationId = threadId))
                    }
                }
            } finally {
                client.forgetDraftRuntime(draft)
            }
        })
}

/** No RPC, no daemon bind, no provider-private header. This captures the visible
 * user's staged controls and exact OS path; Rust resolves and recovers codexOwner. */
private fun CodexSessionFacade.codexSendIntent(
    profile: String, thread: String?, focused: com.agclio.domain.model.Conversation?,
    params: JsonObject, projectedRuntime: String?, route: String,
): AgclioSessionClient.CodexCommandBinding {
    val runtime = projectedRuntime ?: thread?.let(client::runtimeIdForThread)
    val persistence = runtime?.let(RustPublicServices::memoryScope)
    val executorRevision = LinuxEnvironmentManager.executorChanges.value
    val bridge = java.util.concurrent.atomic.AtomicReference(LocalServerManager.rustHostConnection().generation)
    val revision = permissionSelectionRevision.get()
    val choice = focused?.id?.let(sessionPermissionChoices::get)
    val mode = choice?.mode ?: "inherit"
    fun permissionFailure(): String? = focused?.let {
        if (choice == null && requestedPermission.value != "inherit")
            application.getString(com.agclio.core.resources.R.string.composer_codex_scope)
        else permissionDispatchError(it.id, mode, choice?.scope, revision)
    }
    fun current(): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || AgentPersistentStorage.activeProfile(application) != profile ||
            RustPublicServices.sharedBridgeScope() != route ||
            LinuxEnvironmentManager.executorChanges.value != executorRevision ||
            (runtime != null && RustPublicServices.memoryScope(runtime) != persistence) ||
            (focused != null && (currentConversation.value?.id != focused.id || permissionFailure() != null))) return false
        val active = LocalServerManager.rustHostConnection().generation
        if (active != null) bridge.compareAndSet(null, active)
        return bridge.get() == active
    }
    if (!current()) throw IOException(permissionFailure() ?: "Codex 会话已切换，请重新操作。")

    val mapped = params.toMutableMap()
    val cwd = (params["cwd"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    if (cwd != null) {
        val target = runtime?.let { RuntimeEnvironments.byId(application, it) }
            ?: throw IOException("无法确认 Codex 会话的原运行环境。")
        mapped["cwd"] = JsonPrimitive(RustCodexRuntime.workingDirectory(application, target, cwd))
    }
    val model = (params["model"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        ?: focused?.let { _selectedModelId.value.takeIf(String::isNotBlank) }
    val pendingPlan = focused?.id?.let(this::stagedCodexPlan)
    val effort = if (focused != null && model != null) scopedCodexEffort(focused.id, model) else null
    if (model != null) mapped.putIfAbsent("model", JsonPrimitive(model))
    if (!effort.isNullOrBlank()) mapped.putIfAbsent("effort", JsonPrimitive(effort))
    if (mode != "inherit" || pendingPlan != null) mapped["permissionMode"] = JsonPrimitive(mode)
    if (pendingPlan != null) mapped["planMode"] = JsonPrimitive(pendingPlan)
    if (mode != "inherit" || pendingPlan != null) {
        // This is a consent fence, NOT routing: a named permission must not be
        // carried into a restarted provider which may define it differently.
        val consent = if (mode != "inherit") choice?.scope?.generation
            else RustCodexRuntime.activeGeneration(application, runtime)
        mapped["agclioControlOwner"] = JsonPrimitive(consent ?: throw IOException("Codex 权限或计划作用域已改变，请重新确认。"))
    }
    return AgclioSessionClient.CodexCommandBinding(null, JsonObject(mapped), ::current, runtimeId = runtime)
}

/** The generic Team host actor goes through the existing MCP/TeamControl authority.
 * Rust claims and revokes the exact native lease; Android only attaches its local
 * tool-delivery adapter after the returned owner has been verified. No pre-launch
 * Codex app-server binding is requested, and no generation header is emitted. */
private suspend fun CodexSessionFacade.prepareTeamRoot(
    conversation: com.agclio.domain.model.Conversation,
    profile: String,
    expectedRuntime: String?,
    params: MutableMap<String, kotlinx.serialization.json.JsonElement>,
    current: () -> Boolean,
): (suspend (JsonObject?) -> Unit)? {
    if (conversation.readOnly || !RustCodexRuntime.managesLocal(application)) return null
    val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return null
    val runtime = NativeTeamRuntime.get(application)
    if ((AgentPreferences.hasChosenSync(application) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(application))) ||
        runtime.scopedRootFor(TeamNativeOwner(profile,ProviderId.CODEX.wire,conversation.id,expectedRuntime)) != null
    ) return null
    // Generic local Bridge startup is host responsibility, never provider-specific.
    LocalServerManager.prepareLocalChatHost(application)
    check(current()) {"Codex Team 所属连接已切换"}
    val enrollment = runtime.enrollLocal() ?: return null
    params["agclioTeamActor"] = JsonPrimitive(enrollment.actor)
    return complete@{ snapshot ->
        if (snapshot == null) {
            runtime.revoke(enrollment)
            return@complete
        }
        val nativeExt = snapshot["nativeExt"] as? JsonObject
        val root = nativeExt?.get("codexTeamRoot") as? JsonObject
        val owner = nativeExt?.get("codexOwner") as? JsonObject
        val ownerRuntime = (owner?.get("runtimeId") as? JsonPrimitive)?.contentOrNull
        val generated = (root?.get("generation") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val actor = (root?.get("actor") as? JsonPrimitive)?.contentOrNull
        val thread = ((snapshot["key"] as? JsonObject)?.get("conversationId") as? JsonPrimitive)?.contentOrNull
        if (actor != enrollment.actor || generated == null || ownerRuntime.isNullOrBlank() ||
            (owner?.get("generation") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() != generated ||
            (expectedRuntime != null && ownerRuntime != expectedRuntime) || thread.isNullOrBlank()) {
            runtime.revoke(enrollment)
            return@complete
        }
        val commands = AgclioSessionClient(
            baseUrlProvider = { enrollment.host.baseUrl },
            headersProvider = { mapOf(enrollment.host.authHeaderName to "1") },
        )
        val key = SessionKey(profile, ProviderId.CODEX, thread)
        // Exact actor + session owner is enforced on the original authenticated
        // host, including when the UI scope has since changed. This is cleanup,
        // not an authorization to dispatch a fresh task.
        val owned = enrollment.copy(releaseNative = {
            commands.nativeAction(key, "team_release", buildJsonObject { put("actor", actor) },
                mayDispatch = { enrollment.host.isAlive }, prepareHostTransport = false)
        })
        if (!current()) {
            runtime.revoke(owned)
            return@complete
        }
        val binding=runCatching {
            RustCodexRuntime.withExistingBinding(application,ownerRuntime) { native ->
                check(native.generation == generated && native.profile == profile &&
                    native.session === enrollment.host && native.sharedServerUrl == null) {"Codex Team owner changed"}
                native
            }
        }.getOrNull()
        if (binding == null || !current()) {
            runtime.revoke(owned)
            return@complete
        }
        val cwd = (params["cwd"] as? JsonPrimitive)?.contentOrNull ?: workspace
        fun live() = !AuthPreferences.isRemoteEndpoint() && RustCodexRuntime.isActiveBinding(application,binding) &&
            AgentPersistentStorage.activeProfile(application) == profile
        val starting = runCatching {
            runtime.registerRoot(thread, AgentKind.CODEX, conversation.modelId, conversation.title, owned,
                TeamRuntimeBinding(binding.runtime, workspace, cwd, profile, ::live), canDispatch = { true }, nativeOwner=TeamNativeOwner(profile,ProviderId.CODEX.wire,thread,binding.runtime.id,generated.toString())) { text, mode ->
                if (mode != TeamDeliveryMode.QUEUE || !live()) false
                else {
                    val receipt = commands.nativeAction(key, "team_deliver", buildJsonObject {
                        put("actor", actor)
                        put("text", text)
                        put("receiptId", "agclio-team-${UUID.nameUUIDFromBytes((thread + ':' + text).toByteArray())}")
                    }, mayDispatch = ::live, prepareHostTransport = false).getOrNull() as? JsonObject
                    val wake = (receipt?.get("wakeConfirmed") as? JsonPrimitive)?.booleanOrNull
                    if (wake != null && live()) runtime.setWakeUnconfirmed(thread,!wake,"codex")
                    (receipt?.get("accepted") as? JsonPrimitive)?.booleanOrNull == true
                }
            }
        }
        if (starting.isFailure) runtime.revoke(owned)
    }
}
