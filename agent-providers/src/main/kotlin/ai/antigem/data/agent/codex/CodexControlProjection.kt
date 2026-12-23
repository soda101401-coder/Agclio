package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal fun codexPreparedTransition(value: String?): AgentControlTransition? =
    value?.let { AgentControlTransition(it, AgentControlWriteState.PreparedForNextTurn) }

/** Inheritance is the App's next action, not a native permission profile. */
internal fun projectCodexPermissionControl(
    id: String, label: String, choices: List<AgentControlChoice>,
    reportedProfileId: String?, inherit: Boolean, stagedId: String?,
): AgentControl {
    val nativeProfiles = id == "permission-profile"
    val observedId = reportedProfileId.takeIf { nativeProfiles }
    val nextId = if (inherit) "inherit" else stagedId
    return AgentControl(
        id, label, observedId, choices, category = "permission", confirmedWrite = nativeProfiles,
        transition = codexPreparedTransition(nextId?.takeUnless { it == observedId }),
    )
}

internal fun CodexSessionFacade.codexControlBinding(
    conversationId: String?, modelId: String, scope: AgentControlScope,
): AgentControlBinding? {
    val conv = currentConversation.value?.takeIf { it.id == conversationId && isFocusedNativeChat(it) && !it.readOnly }
        ?: return null
    if (scope != AgentControlScope.SESSION || modelId != selectedModelId.value) return null
    return AgentControlBinding(
        confirmedChatOptionsScope() ?: return null, scope, conv.id,
        conv.sessionId.takeUnless { isCodexDraftId(conv.id) },
        conv.workspaceUri, modelId,
    )
}

internal fun CodexSessionFacade.ownsCodexControl(request: AgentControlRequest): Boolean =
    request.binding.let { it == codexControlBinding(it.conversationId, it.modelId, it.scope) }

internal fun CodexSessionFacade.preparedCodexScope(conv: Conversation): CodexPreparedScope =
    CodexPreparedScope(conv.id, sessionControlsKey(conv.id)?.owner, conv.workspaceUri, conv.workingDirectory)

internal fun CodexSessionFacade.stageCodexEffort(conv: Conversation, model: String, value: String) {
    effortSelectionRevision.incrementAndGet()
    preparedEffort.value = CodexEffortChoice(preparedCodexScope(conv), model, value)
}

internal fun CodexSessionFacade.scopedCodexEffort(
    threadId: String?, model: String, staged: CodexEffortChoice? = preparedEffort.value,
): String? {
    val conv = currentConversation.value?.takeIf { it.id == threadId } ?: return null
    return staged?.takeIf {
        it.matchesModel(model) && it.scope.matches(conv.id, sessionControlsKey(conv.id)?.owner, conv.workspaceUri, conv.workingDirectory)
    }?.effort
}

internal fun CodexSessionFacade.scopedCodexServiceTier(threadId: String, model: String): CodexSessionFacade.NativeServiceTierChoice? {
    val conv = currentConversation.value?.takeIf { it.id == threadId } ?: return null
    return _nativeServiceTierChoice.value?.takeIf {
        it.modelId == model && it.scope.matches(conv.id, sessionControlsKey(conv.id)?.owner, conv.workspaceUri, conv.workingDirectory)
    }
}

internal fun CodexSessionFacade.consumeCodexServiceTier(sent: CodexSessionFacade.NativeServiceTierChoice) {
    _nativeServiceTierChoice.update { if (it?.operation === sent.operation) null else it }
}

internal fun CodexSessionFacade.promotePreparedCodexControls(draftId: String, threadId: String) {
    fun CodexPreparedScope.promoted() = copy(thread = threadId, owner = sessionControlsKey(threadId)?.owner)
    _planMode.update { if (it?.scope?.thread == draftId) CodexPlanChoice(it.scope.promoted(), it.plan) else it }
    preparedEffort.update { if (it?.scope?.thread == draftId) CodexEffortChoice(it.scope.promoted(), it.model, it.effort) else it }
    _nativeServiceTierChoice.update {
        if (it?.scope?.thread == draftId) CodexSessionFacade.NativeServiceTierChoice(it.scope.promoted(), it.modelId, it.tierId, it.operation)
        else it
    }
}

internal fun CodexSessionFacade.codexPreparedEffort(threadId: String?, model: String, staged: String?, preferred: String): String? =
    effectiveCodexEffort(
        staged.orEmpty(), preferred.takeUnless(::isCodexPersistentEffort).orEmpty(),
        modelDefaultEffort[model], modelEfforts[model].orEmpty(), useDraftDefault = isCodexDraftId(threadId),
    )

internal fun CodexSessionFacade.effectiveCodexEffortForTurn(threadId: String?, model: String): String? =
    codexPreparedEffort(threadId, model, scopedCodexEffort(threadId, model), prefs.effort.value)
        ?: threadId?.let { observedCodexControls(it).effortForModel(model, modelEfforts[model].orEmpty()) }

private data class CodexControlReadback(val conversation: Conversation, val key: CodexSessionControlsKey?, val settings: CodexSessionControls?)

private fun CodexSessionFacade.observeCodexSession() = combine(
    currentConversation, sessionControls, RustCodexRuntime.bindingRevision,
) { conv, snapshots, _ ->
    conv?.takeIf { isFocusedNativeChat(it) && !it.readOnly }?.let {
        val key = sessionControlsKey(it.id)
        CodexControlReadback(it, key, key?.let { snapshots[it] })
    }
}.distinctUntilChanged()

internal fun CodexSessionFacade.observeCodexModeControl(): Flow<AgentControl?> =
    combine(observeCodexSession(), _planMode, nativeModePresets) { current, staged, presets ->
        current?.let {
            val conv = it.conversation
            val next = staged?.forSession(conv.id, it.key?.owner, conv.workspaceUri, conv.workingDirectory)
            projectCodexModeControl(conv.id, it.settings?.plan, next,
                presets.takeIf { modelCatalogOwner?.first == modelCatalogScope() }, application::getString)
        }
    }.distinctUntilChanged()

private data class CodexEffortControlState(val model: String, val options: CodexPersistentModeOptions, val observed: String?, val staged: String?)

private fun CodexSessionFacade.observeCodexEffortState() = combine(
    observeCodexSession(), selectedModelId, efforts, preparedEffort, prefs.effort,
) { current, model, choices, staged, preferred ->
    current?.let {
        val conv = it.conversation
        val selected = staged?.takeIf { candidate ->
            candidate.matchesModel(model) && candidate.scope.matches(conv.id, it.key?.owner, conv.workspaceUri, conv.workingDirectory)
        }?.effort
        CodexEffortControlState(model, CodexPersistentModeOptions(choices), it.settings.effortForModel(model, choices),
            codexPreparedEffort(conv.id, model, selected, preferred))
    }
}

internal fun CodexSessionFacade.observeCodexEffort(): Flow<String> =
    observeCodexEffortState().map { (it?.staged ?: it?.observed).orEmpty() }.distinctUntilChanged()

internal fun CodexSessionFacade.observeCodexReasoningControl(model: String): Flow<AgentControl?> =
    observeCodexEffortState().mapControl { state ->
        if (state == null || state.model != model || state.options.regularEfforts.isEmpty()) return@mapControl null
        if (state.observed?.let(::isCodexPersistentEffort) == true && state.staged == null) return@mapControl null
        val descriptions = modelEffortDescriptions[model].orEmpty()
        val choices = state.options.regularEfforts.map {
            AgentControlChoice(it, effortDisplayLabel(it), description = descriptions[it].orEmpty())
        }
        AgentControl("reasoning", application.getString(R.string.agent_control_reasoning),
            state.observed?.takeIf { it in state.options.regularEfforts }, choices, category = "thought_level",
            transition = codexPreparedTransition(state.staged?.takeIf { it in state.options.regularEfforts }))
    }

internal fun CodexSessionFacade.observeCodexPersistentControl(model: String): Flow<AgentControl?> =
    observeCodexEffortState().mapControl { state ->
        if (state == null || state.model != model || state.options.persistentEffort == null) return@mapControl null
        val active = state.observed?.let(::isCodexPersistentEffort)
        val staged = state.staged?.let(::isCodexPersistentEffort)?.takeIf { it != active }
        AgentControl("persistent", application.getString(R.string.agclio_attachment_menu_codex_persistent), active?.toString(),
            listOf(AgentControlChoice("false", application.getString(R.string.agclio_ui_off)),
                AgentControlChoice("true", application.getString(R.string.agclio_composer_on))),
            category = "model_config", type = AgentControlType.TOGGLE, placement = AgentControlPlacement.QUICK,
            transition = codexPreparedTransition(staged?.toString()))
    }

private fun Flow<CodexEffortControlState?>.mapControl(project: (CodexEffortControlState?) -> AgentControl?): Flow<AgentControl?> =
    map(project).distinctUntilChanged()

internal fun CodexSessionFacade.selectTypedCodexControl(request: AgentControlRequest) {
    if (!ownsCodexControl(request)) return
    val binding = request.binding
    selectChatOptionImpl(binding.conversationId, binding.modelId, request.optionId, request.choiceId)
}

internal fun CodexSessionFacade.selectConfirmedTypedCodexControl(
    request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit,
) {
    if (!ownsCodexControl(request)) {
        onComplete(AgentControlWriteState.Rejected())
        return
    }
    val binding = request.binding
    selectConfirmedChatOptionImpl(binding.conversationId, binding.modelId, request.optionId, request.choiceId) {
        onComplete(if (it && request.choiceId != "inherit") AgentControlWriteState.PreparedForNextTurn
            else if (it) AgentControlWriteState.Accepted else AgentControlWriteState.Rejected())
    }
}
