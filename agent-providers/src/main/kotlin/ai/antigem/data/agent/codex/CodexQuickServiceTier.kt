package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Reads only: a session/config default displayed here must never become a one-turn override. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun CodexSessionFacade.observeQuickSpeed(model: String) = combine(
    currentConversation.map { it?.takeIf(::isFocusedNativeChat)?.let { c -> Triple(c.id, c.workingDirectory, c.workspaceUri) } }.distinctUntilChanged(),
    nativeServiceTiers.map { it[model].orEmpty() }.distinctUntilChanged(), RustCodexRuntime.bindingRevision
) { target, options, _ ->
    Triple(target, options, target?.first?.let(::sessionControlsKey)?.owner)
}.distinctUntilChanged().flatMapLatest { (target, options, owner) ->
    if (target == null || options.isEmpty() || owner == null) return@flatMapLatest flowOf(null as AgentControl?)
    val id = target.first
    val isDraft = id.startsWith("codex-new-")
    val configured = flow {
        emit(null as JsonElement?)
        if (!isDraft) return@flow
        val conv = currentConversation.value?.takeIf { it.id == id } ?: return@flow
        val value = try {
            val binding = if (client.usesRustRuntime()) RustCodexRuntime.existingBinding(application, modelCatalogScope())
                ?.takeIf { it.bindingId == owner } ?: return@flow else null
            val cwd = executionDirectory(conv, binding?.runtime)
            client.rpc("config/read", buildJsonObject {
                put("includeLayers", false)
                cwd?.let { put("cwd", it) }
            }, binding = binding).getOrThrow().obj().o("config")?.get("service_tier")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        if (value != null) emit(value)
    }
    val choices = options.map { AgentControlChoice(it.id, it.name, it.description) }
    val ids = choices.map { it.id }
    val defaultId = options.firstOrNull { it.catalogDefault }?.id
    combine(configured, nativeServiceTierChoice, sessionControls) { config, choice, sessions ->
        val override = choice?.takeIf { it.modelId == model && it.scope.matches(id, owner, target.third, target.second) }?.tierId
        val inherited = if (isDraft) config else sessions[CodexSessionControlsKey(id, owner)]?.tier
        val inheritedId = codexQuickTier(inherited, defaultId, ids)
        val follow = AgentControlChoice(CODEX_FOLLOW_TIER, application.getString(R.string.agclio_native_chat_codex_follow_session))
        AgentControl("speed", application.getString(R.string.codex_control_next_turn_speed),
            inheritedId, listOf(follow) + choices, category = "speed",
            transition = codexPreparedTransition(override?.takeIf { it in ids }))
    }
}
