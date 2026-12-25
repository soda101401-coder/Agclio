package ai.antigem.data.agent.codex

import ai.antigem.data.context.DotSessionProfileRegistry
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamNativeOwner
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.domain.model.AgentKind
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
    // Dot, cloud, Paseo and ACP keep their current specialized owners.
    if (focused != null && (focused.paseo || focused.acpProvider != null || focused.isCloud ||
            DotSessionProfileRegistry.resolve(focused) != null)) return null
    val thread = id ?: focused?.id?.takeIf(::isCodexDraftId)
    val projectedRuntime = thread?.takeUnless(::isCodexDraftId)?.let(rustBackend::sessionRuntimeId)
    if (command == "send") return codexSendIntent(profile, thread, focused, params, projectedRuntime, route)

    // Rust owns all readiness decisions; this callback only consumes an attested host binding
    // to map platform paths, validate scoped user intent and enroll the native Team tool.
    val binding = run {
        val draft = thread?.takeIf(::isCodexDraftId)
        draft?.let(client::pinDraftRuntime)
        val existing = thread?.takeUnless(::isCodexDraftId)
        val runtime = if(existing!=null) projectedRuntime ?: client.runtimeIdForThread(existing)
            else draft?.let(client::runtimeIdForThread) ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val receipt=rustBackend.providerAction("runtime/prepare",buildJsonObject{existing?.let{put("conversationId",it)}},runtimeId=runtime).getOrThrow() as? JsonObject
            ?: throw IOException("Codex runtime receipt missing")
        val ready=(receipt["runtimeId"] as? JsonPrimitive)?.contentOrNull ?: throw IOException("Codex runtime missing")
        val generation=(receipt["generation"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: throw IOException("Codex generation missing")
        check(runtime==null||runtime==ready){"Codex 原运行环境已切换"}
        RustCodexRuntime.withExistingBinding(application,ready){native->
            check(native.generation==generation && native.profile==profile){"Codex native generation changed"}; native
        }
    }
    if (binding == null || binding.profile != profile ||
        AgclioSessionClient.CAPABILITY !in binding.session.capabilities) {
        throw IOException("Codex 原运行环境不可用，请重新打开会话。")
    }

    val checksTurn = command == "create"
    val permissionRevision = permissionSelectionRevision.get()
    val choice = focused?.id?.let(sessionPermissionChoices::get)
    val mode = choice?.mode ?: "inherit"
    fun permissionFailure(): String? = focused?.let {
        if (choice == null && requestedPermission.value != "inherit") {
            application.getString(ai.antigem.core.resources.R.string.composer_codex_scope)
        } else permissionDispatchError(it.id, mode, choice?.scope, permissionRevision)
    }
    fun current(): Boolean = !AuthPreferences.isRemoteEndpoint() &&
        route == RustPublicServices.sharedBridgeScope() &&
        RustCodexRuntime.isActiveBinding(application, binding) &&
        (!checksTurn || focused == null ||
            (currentConversation.value?.id == focused.id && permissionFailure() == null))
    if (!current()) throw IOException(permissionFailure() ?: "Codex 会话已切换，请重新操作。")

    var creationTier: CodexSessionFacade.NativeServiceTierChoice? = null
    val mapped = params.toMutableMap()
    if (command == "create") {
        val cwd = (params["cwd"] as? JsonPrimitive)?.contentOrNull
        mapped["cwd"] = JsonPrimitive(RustCodexRuntime.workingDirectory(application, binding.runtime, cwd))
        val model = (params["model"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: focused?.let { _selectedModelId.value.takeIf(String::isNotBlank) }
        if (model != null) mapped.putIfAbsent("model", JsonPrimitive(model))
        if (mode != "inherit") mapped["permissionMode"] = JsonPrimitive(mode)
        mapped.putIfAbsent("serviceName", JsonPrimitive("Agclio"))
        creationTier = focused?.let { conv -> nativeServiceTierChoice.value?.takeIf { staged ->
            staged.modelId == model && staged.scope.matches(conv.id,binding.bindingId,conv.workspaceUri,conv.workingDirectory) &&
                model?.let { nativeServiceTiers.value[it] }.orEmpty().any { it.id == staged.tierId }
        } }
        creationTier?.let { mapped.putIfAbsent("serviceTier",JsonPrimitive(it.tierId)) }
    }

    val completeTeam = if ((command == "create" || command == "resume") && focused != null && current()) {
        prepareTeamRoot(focused, binding, profile, mapped, ::current)
    } else null
    return AgclioSessionClient.CodexCommandBinding(
        binding.generation, JsonObject(mapped), ::current,
        finishTeamEnrollment = completeTeam,
        onCreated = { threadId ->
            // Native owner is already persisted in the Rust creation receipt.
            if (thread != null && isCodexDraftId(thread)) {
                // Confirmed native thread/start consumes the explicit draft speed only.
                creationTier?.let { chosen -> if (mapped["serviceTier"] == JsonPrimitive(chosen.tierId)) _nativeServiceTierChoice.compareAndSet(chosen,null) }
                promotePreparedCodexControls(thread, threadId)
                sessionPermissionChoices.remove(thread)?.let {
                    sessionPermissionChoices[threadId] = it.copy(scope = it.scope.copy(conversationId = threadId))
                }
                client.forgetDraftRuntime(thread)
            }
        },
    )
}

/** No RPC, no daemon bind, no provider-private header. This captures the visible
 * user's staged controls and exact OS path; Rust resolves and recovers codexOwner. */
private fun CodexSessionFacade.codexSendIntent(
    profile: String, thread: String?, focused: ai.antigem.domain.model.Conversation?,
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
            application.getString(ai.antigem.core.resources.R.string.composer_codex_scope)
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

/** Only the Android host binding stays here. The checked MCP owner and queue live in Rust. */
private suspend fun CodexSessionFacade.prepareTeamRoot(
    conversation: ai.antigem.domain.model.Conversation,
    binding: RustCodexRuntime.Binding,
    profile: String,
    params: MutableMap<String, kotlinx.serialization.json.JsonElement>,
    current: () -> Boolean,
): (suspend (JsonObject?) -> Unit)? {
    if (binding.sharedServerUrl != null || conversation.readOnly || !RustCodexRuntime.managesLocal(application)) return null
    val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return null
    val runtime = NativeTeamRuntime.get(application)
    if ((AgentPreferences.hasChosenSync(application) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(application))) ||
        runtime.sessions.value.any { it.sessionId == conversation.id && !it.status.isTerminal }
    ) return null
    val enrollment = runtime.enroll(binding.session) ?: return null
    params["agclioTeamActor"] = JsonPrimitive(enrollment.actor)
    val commands = AgclioSessionClient(
        baseUrlProvider = { binding.session.baseUrl },
        headersProvider = { mapOf(binding.session.authHeaderName to "1") },
    )
    val headers = mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to binding.generation.toString())
    return complete@{ snapshot ->
        if (!current() || snapshot == null) {
            runtime.revoke(enrollment)
            return@complete
        }
        val root = (snapshot["nativeExt"] as? JsonObject)?.get("codexTeamRoot") as? JsonObject
        val generated = (root?.get("generation") as? JsonPrimitive)?.contentOrNull
        val actor = (root?.get("actor") as? JsonPrimitive)?.contentOrNull
        val thread = ((snapshot["key"] as? JsonObject)?.get("conversationId") as? JsonPrimitive)?.contentOrNull
        if (actor != enrollment.actor || generated != binding.generation.toString() || thread.isNullOrBlank()) {
            runtime.revoke(enrollment)
            return@complete
        }
        val key = SessionKey(profile, ProviderId.CODEX, thread)
        val cwd = (params["cwd"] as? JsonPrimitive)?.contentOrNull ?: workspace
        fun live() = !AuthPreferences.isRemoteEndpoint() && RustCodexRuntime.isActiveBinding(application, binding) &&
            AgentPersistentStorage.activeProfile(application) == profile
        val owned = enrollment.copy(releaseNative = {
            commands.nativeAction(key, "team_release", buildJsonObject { put("actor", actor) }, headers)
        })
        val starting = runCatching {
            runtime.registerRoot(thread, AgentKind.CODEX, conversation.modelId, conversation.title, owned,
                TeamRuntimeBinding(binding.runtime, workspace, cwd, profile, ::live), canDispatch = { true }, nativeOwner=TeamNativeOwner(profile,ProviderId.CODEX.wire,thread,binding.runtime.id,binding.generation.toString())) { text, mode ->
                if (mode != TeamDeliveryMode.QUEUE || !live()) false
                else {
                    val receipt = commands.nativeAction(key, "team_deliver", buildJsonObject {
                        put("actor", actor)
                        put("text", text)
                        put("receiptId", "agclio-team-${UUID.nameUUIDFromBytes((thread + ':' + text).toByteArray())}")
                    }, headers, mayDispatch = ::live).getOrNull() as? JsonObject
                    val wake = (receipt?.get("wakeConfirmed") as? JsonPrimitive)?.booleanOrNull
                    if (wake != null && live()) runtime.setWakeUnconfirmed(thread,!wake,"codex")
                    (receipt?.get("accepted") as? JsonPrimitive)?.booleanOrNull == true
                }
            }
        }
        if (starting.isFailure) runtime.revoke(owned)
    }
}
