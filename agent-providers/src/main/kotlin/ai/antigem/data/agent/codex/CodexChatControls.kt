package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import ai.antigem.data.agent.codex.CodexChatBackend.*

internal fun CodexChatBackend.recordEffectivePermission(threadId: String, raw: JsonObject?, fromSettings: Boolean,
        binding: RustCodexRuntime.Binding?) {
    if (threadId != wantedId || threadId != store.currentConversation.value?.id || raw == null) return
    val sandboxKey = if (fromSettings) "sandboxPolicy" else "sandbox"
    if (!raw.containsKey("activePermissionProfile") && !raw.containsKey("approvalPolicy") &&
        !raw.containsKey(sandboxKey)) return
    val origin = defaultAccountScope()
    effectivePermissionJob?.cancel()
    effectivePermissionJob = backendScope.launch(worker) {
        val result = RustPermissionManager.codexEffectivePermission(application, threadId, raw.toString(), fromSettings)
            ?: return@launch
        ensureActive()
        if (threadId == wantedId && threadId == store.currentConversation.value?.id &&
            (if (binding == null) origin == defaultAccountScope() else RustCodexRuntime.isActiveBinding(application, binding))) {
            _effectivePermission.value = CodexEffectivePermission(result.threadId, result.profileId, result.approvalPolicy, result.sandboxType)
        }
    }
}

internal fun CodexChatBackend.restorePermissionChoice(conv: Conversation) {
    val choice = sessionPermissionChoices[conv.id]
    requestedPermission.value = choice?.takeIf { runCatching { it.scope == permissionScope(conv) }.getOrDefault(false) }?.mode ?: "inherit"
}

internal fun CodexChatBackend.permissionScope(conv: Conversation) : PermissionScope = PermissionScope(
    conv.id, executionDirectory(conv),
    RustCodexRuntime.runtimeForPaths(application, client.runtimeIdForThread(conv.id))?.identity?.id
        ?: AuthPreferences.currentBridgeHttpUrl,
    RustCodexRuntime.activeGeneration(application, client.runtimeIdForThread(conv.id))
)

/** A named profile can mean different permissions on another project or host. */
internal fun CodexChatBackend.nativePermissionNeedsReviewImpl(): Boolean {
    val mode = requestedPermission.value
    if (CodexPreferences.nativeProfileId(mode) == null) return false
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return true
    return !runCatching { sessionPermissionChoices[conv.id] == ScopedNativePermission(mode, permissionScope(conv)) }.getOrDefault(false)
}

internal fun CodexChatBackend.permissionScopeError(conv: Conversation, mode: String) : String? {
    if (mode == "inherit") return null
    val matches = runCatching { sessionPermissionChoices[conv.id] == ScopedNativePermission(mode, permissionScope(conv)) }.getOrDefault(false)
    return if (matches) null else application.getString(R.string.composer_codex_scope)
}

internal fun CodexChatBackend.observeChatOptionsImpl(modelId: String) : Flow<List<AgentControl>> {
    val focused = currentConversation.map { it?.let { conv -> conv.id to conv.workingDirectory } }.distinctUntilChanged()
    val hostGeneration = LocalServerManager.rustHostStatus.map { LocalServerManager.rustHostConnection().generation }.distinctUntilChanged()
    val modes = combine(planMode, nativeModePresets) { plan, presets ->
        val choices = presets.mapNotNull { preset ->
            val id = when (preset.str("mode")) { "default" -> "build"; "plan" -> "plan"; else -> return@mapNotNull null }
            AgentControlChoice(id, application.getString(if (id == "plan") R.string.quick_permission_plan else R.string.codex_control_execute))
        }.distinctBy { it.id }.sortedBy { it.id != "build" }
        val selectedModeId = when (plan) {
            true -> "plan"
            false, null -> if (choices.any { it.id == "build" }) "build" else choices.firstOrNull()?.id
        }
        AgentControl("mode", application.getString(R.string.agent_control_mode), selectedModeId,
            choices,
            category = "mode")
    }
    val reasoning = combine(efforts, effort, selectedModelId) { choices, selected, activeModel ->
        if (activeModel != modelId || isCodexPersistentEffort(selected)) return@combine null
        val advertised = CodexPersistentModeOptions(choices)
        val descriptions = modelEffortDescriptions[modelId].orEmpty()
        val resolvedEffort = advertised.regularEffort(selected, prefs.effort.value, modelDefaultEffort[modelId])
        AgentControl("reasoning", application.getString(R.string.agent_control_reasoning), resolvedEffort, advertised.regularEfforts.map { e ->
            AgentControlChoice(e, when {
                e.equals("medium", true) -> "Med"
                e.equals("xhigh", true) -> "XHigh"
                else -> e.replaceFirstChar { it.uppercase() }
            }, description = descriptions[e].orEmpty())
        }, category = "thought_level")
    }
    val speed = combine(focused, nativeServiceTiers, nativeServiceTierChoice) { target, tiers, selected ->
        if (target == null) null else AgentControl("speed", application.getString(R.string.codex_control_next_turn_speed),
            selected?.takeIf { it.conversationId == target.first && it.modelId == modelId }?.tierId,
            serviceTierOptions(tiers[modelId]).map { option ->
                AgentControlChoice(option.id, option.name, option.description)
            }, category = "speed")
    }
    // Read the native policy once per focused service/workspace, not on each local choice.
    val permissions = combine(focused, hostGeneration, state) { target, generation, status ->
        Triple(target, generation, status)
    }.distinctUntilChanged().flatMapLatest { (target, generation, _) ->
        flow {
            emit(null as AgentControl?)
            if (generation == null) return@flow
            val policy = nativePolicy().getOrNull() ?: return@flow
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (currentConversation.value?.let { it.id to it.workingDirectory } != target) return@flow
            emitAll(combine(permissionMode, effectivePermission) { mode, _ ->
                mode to nativePermissionNeedsReview()
            }.distinctUntilChanged().mapLatest { (mode, needsReview) ->
                val catalog = resolvePermissionCatalog(policy, mode, needsReview)
                val shortcuts = catalog?.shortcuts.orEmpty()
                if (shortcuts.isEmpty()) null else {
                    val optionId = if (catalog?.source == "codex-native") "permission-profile" else "permission"
                    val selectedShortcut = shortcuts.firstOrNull { it.selected }
                    val activeNonShortcut = if (mode != "inherit" && !needsReview && selectedShortcut == null) {
                        catalog?.options?.firstOrNull { it.selected && shortcuts.none { s -> s.id == it.id } }
                    } else null
                    val displayedChoices = buildList {
                        add(AgentControlChoice("inherit", application.getString(R.string.quick_permission_default)))
                        shortcuts.forEach { option ->
                            add(AgentControlChoice(option.id, option.id, permissionKind = option.kind))
                        }
                        if (activeNonShortcut != null) {
                            add(AgentControlChoice(activeNonShortcut.id, activeNonShortcut.id, permissionKind = activeNonShortcut.kind))
                        }
                    }
                    val selectedPermissionId = when {
                        mode == "inherit" || needsReview -> "inherit"
                        selectedShortcut != null -> selectedShortcut.id
                        activeNonShortcut != null -> activeNonShortcut.id
                        else -> "inherit"
                    }
                    AgentControl(
                        optionId,
                        application.getString(R.string.composer_next_permissions),
                        selectedPermissionId,
                        displayedChoices,
                        category = "permission",
                        confirmedWrite = optionId == "permission-profile"
                    )
                }
            })
        }
    }
    val persistent = combine(currentConversation, persistentMode) { conversation, selection ->
        if (selection == null || selection.modelId != modelId || !isFocusedNativeChat(conversation) || conversation?.readOnly == true) {
            return@combine null
        }
        AgentControl(
            id = "persistent",
            label = application.getString(R.string.agclio_attachment_menu_codex_persistent),
            selectedId = selection.enabled.toString(),
            choices = listOf(
                AgentControlChoice("false", application.getString(R.string.agclio_ui_off)),
                AgentControlChoice("true", application.getString(R.string.agclio_composer_on)),
            ),
            category = "model_config",
            type = AgentControlType.TOGGLE,
            placement = AgentControlPlacement.QUICK,
        )
    }
    return combine(modes, reasoning, speed, permissions, persistent) { mode, reasoningOption, speedOption, permission, persistentOption ->
        listOfNotNull(mode, reasoningOption, speedOption, permission, persistentOption).filter { it.choices.isNotEmpty() }
    }
}

internal fun CodexChatBackend.selectChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
    val conv = currentConversation.value
    if (conv?.id != conversationId || (conv != null && (conv.agent != kind || conv.acpProvider != null || conv.paseo)) ||
        selectedModelId.value != modelId) return
    when (optionId) {
        "mode" -> when (choiceId) {
            "inherit" -> setPlanMode(null)
            "build", "plan" -> {
                val nativeId = if (choiceId == "build") "default" else "plan"
                val preset = nativeModePresets.value.firstOrNull { it.str("mode") == nativeId } ?: return
                val model = preset.str("model")?.takeIf { it.isNotBlank() && it != "null" }
                if (model != null && model != selectedModelId.value) {
                    if (availableModels.value.none { it.id == model }) return
                    selectModel(model)
                }
                // Apply the server preset without changing the user's global effort preference.
                if (preset.containsKey("reasoning_effort")) {
                    val value = preset["reasoning_effort"]
                    // Explicit null means clear; an omitted field means keep the selection.
                    if (value is JsonPrimitive && value != JsonNull && value.content in modelEfforts[selectedModelId.value].orEmpty()) {
                        effortSelectionRevision.incrementAndGet()
                        _effort.value = value.content
                    }
                }
                setPlanMode(nativeId == "plan")
            }
        }
        "reasoning" -> if (choiceId in efforts.value && !isCodexPersistentEffort(choiceId) &&
            !isCodexPersistentEffort(_effort.value)) selectEffort(choiceId)
        "persistent" -> if (conv != null && !conv.readOnly) {
            choiceId.toBooleanStrictOrNull()?.let { setPersistentMode(conv.id, modelId, it) }
        }
        "speed" -> if (serviceTierOptions(nativeServiceTiers.value[modelId]).any { it.id == choiceId })
            selectNativeServiceTier(choiceId.ifBlank { null })
        "permission" -> setPermissionMode(choiceId, conversationId)
        "permission-profile" -> if (choiceId == "inherit") setPermissionMode(choiceId, conversationId)
            else if (conversationId != null) backendScope.launch {
                setNativePermissionProfile(choiceId, conversationId).onFailure {
                    _toasts.tryEmit(it.message ?: application.getString(R.string.composer_codex_switch_failed))
                }
            }
    }
}

internal fun CodexChatBackend.selectConfirmedChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String, onComplete: (Boolean) -> Unit,) {
    val conv = currentConversation.value
    if (optionId != "permission-profile" || conv == null || conv.id != conversationId ||
        conv.agent != kind || conv.acpProvider != null || conv.paseo ||
        selectedModelId.value != modelId) {
        onComplete(false)
        return
    }
    if (choiceId == "inherit") {
        setPermissionMode(choiceId, conversationId)
        onComplete(requestedPermission.value == choiceId)
        return
    }
    backendScope.launch {
        var accepted = false
        try {
            val result = setNativePermissionProfile(choiceId, conversationId)
            accepted = result.isSuccess
            result.onFailure { _toasts.tryEmit(it.message ?: application.getString(R.string.composer_codex_switch_failed)) }
        } finally {
            onComplete(accepted)
        }
    }
}

internal fun CodexChatBackend.effortDisplayLabel(effort: String) : String = when (effort.lowercase()) {
    "none", "off" -> application.getString(R.string.agclio_ui_off)
    "minimal" -> application.getString(R.string.agent_control_minimal)
    "low" -> application.getString(R.string.claude_ui_kit_effort_low)
    "medium" -> application.getString(R.string.claude_ui_kit_effort_medium)
    "high" -> application.getString(R.string.claude_ui_kit_effort_high)
    "xhigh" -> application.getString(R.string.claude_ui_kit_effort_xhigh)
    "max" -> application.getString(R.string.claude_ui_kit_effort_max)
    "ultra" -> application.getString(R.string.composer_effort_ultra)
    else -> effort
}

internal fun CodexChatBackend.selectModelImpl(modelId: String) {
    modelSelectionRevision.incrementAndGet()
    val previousEffort = _effort.value
    if (_selectedModelId.value != modelId) {
        _nativeServiceTierChoice.value = null
        persistentRestore = null
        if (isCodexPersistentEffort(previousEffort)) _effort.value = ""
    }
    _selectedModelId.value = modelId
    val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
    if (current == null || current.id !in created) prefs.setModel(modelId)
    syncEfforts()
    val supportedEfforts = _efforts.value
    val activeEffort = _effort.value
    if (previousEffort.isNotBlank() && !isCodexPersistentEffort(previousEffort) && supportedEfforts.isNotEmpty() && previousEffort !in supportedEfforts && activeEffort.isNotBlank() && activeEffort != previousEffort) {
        _toasts.tryEmit(
            application.getString(R.string.composer_effort_changed, effortDisplayLabel(previousEffort), effortDisplayLabel(activeEffort))
        )
    }
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
    store.currentConversation.value = conv.copy(modelId = modelId)
}

/** Match official TUI catalog/feature/managed-policy constraints; no automatic paid-tier selection. */
internal fun CodexChatBackend.publishNativeServiceTiers(catalog: Map<String, List<NativeServiceTier>>) {
    _nativeServiceTiers.value = catalog
    val choice = _nativeServiceTierChoice.value ?: return
    val options = catalog[choice.modelId]
    if (serviceTierOptions(options).none { it.id == choice.tierId }) {
        if (_nativeServiceTierChoice.compareAndSet(choice, null))
            _toasts.tryEmit(application.getString(R.string.composer_codex_tier_unavailable))
    }
}

internal suspend fun CodexChatBackend.readNativeServiceTiers(models: List<JsonObject>, binding: RustCodexRuntime.Binding?) : Map<String, List<NativeServiceTier>> {
    val advertised = models.filter { it.a("serviceTiers") != null }
    if (advertised.isEmpty()) return emptyMap()
    val flags = nativeFeatures(binding).getOrNull()?.associate { it.name to it.enabled }
    val policy = client.rpc("configRequirements/read", binding = binding)
    if (policy.isFailure || flags == null) return emptyMap()
    val response = policy.getOrThrow().obj()
    val required = response.o("requirements").o("featureRequirements")
    val fast = flags["fast_mode"] == true && required.str("fast_mode") != "false"
    val ultra = flags["ultrafast_mode"] == true && required.str("ultrafast_mode") != "false" &&
        (response.str("supportsIndependentSpeedModes") == "true" || required.str("fast_mode") != "false")
    return advertised.mapNotNull { model ->
        val id = model.str("id") ?: return@mapNotNull null
        val tiers = model.a("serviceTiers").orEmpty().mapNotNull { item ->
            val raw = item.obj()
            val tier = raw.str("id") ?: return@mapNotNull null
            val allowed = when (tier) { "flex" -> true; "ultrafast" -> ultra; else -> fast }
            if (!allowed || tier == "default") null else NativeServiceTier(tier,
                if (tier in setOf("fast", "priority")) application.getString(R.string.agent_control_fast) else raw.str("name") ?: tier,
                if (tier in setOf("fast", "priority")) application.getString(R.string.codex_control_fast_description)
                else raw.str("description").orEmpty())
        }.distinctBy { it.id }
        id to tiers
    }.toMap()
}

internal fun CodexChatBackend.selectNativeServiceTierImpl(tier: String?) {
    if (tier == null) {
        _nativeServiceTierChoice.value = null
        return
    }
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
    val model = _selectedModelId.value
    if (serviceTierOptions(_nativeServiceTiers.value[model]).none { it.id == tier }) return
    _nativeServiceTierChoice.value = NativeServiceTierChoice(conv.id, model, tier)
}

internal fun CodexChatBackend.setPersistentModeImpl(conversationId: String, modelId: String, enabled: Boolean) {
    val current = store.currentConversation.value ?: return
    if (current.id != conversationId || !isFocusedNativeChat(current) || _selectedModelId.value != modelId) return
    val options = CodexPersistentModeOptions(modelEfforts[modelId].orEmpty())
    val nativeEffort = options.persistentEffort ?: return
    val previous = _effort.value
    if (enabled == isCodexPersistentEffort(previous)) return
    val next: String
    if (enabled) {
        persistentRestore = previous.takeIf { it in options.regularEfforts }
            ?.let { PersistentRestore(conversationId, modelId, it) }
        next = nativeEffort
    } else {
        val restored = persistentRestore?.takeIf { it.conversationId == conversationId && it.modelId == modelId }?.effort
        next = options.regularEffort(restored, prefs.effort.value, modelDefaultEffort[modelId]) ?: return
        persistentRestore = null
    }
    effortSelectionRevision.incrementAndGet()
    _effort.value = next
}

internal fun CodexChatBackend.selectEffort(effort: String) {
    effortSelectionRevision.incrementAndGet()
    _effort.value = effort
    prefs.setEffort(effort)
}

internal fun CodexChatBackend.setPlanModeImpl(on: Boolean?) {
    planSelectionRevision.incrementAndGet()
    _planMode.value = on
}

/** Apply the actual next-turn settings, without replacing a newer local choice. */
internal fun CodexChatBackend.observeThreadControls(threadId: String, settings: JsonObject?) {
    val model = settings.str("model")?.takeIf { it.isNotBlank() }
    if (model != null) {
        conversationCatalog.update(threadId, updateFocus = false) { it.copy(modelId = model) }
    }
    if (wantedId != threadId || store.currentConversation.value?.id != threadId || settings == null) return
    nativeControlsRevision++
    val submitted = submittedControls
    val followModel = modelSelectionRevision.get() == submitted.first
    if (followModel && model != null) {
        if (_selectedModelId.value != model) _nativeServiceTierChoice.value = null
        _selectedModelId.value = model
        _efforts.value = modelEfforts[model].orEmpty()
        store.currentConversation.updateFocusedConversation(threadId) { it.copy(modelId = model) }
    }
    if (followModel && effortSelectionRevision.get() == submitted.second && settings.containsKey("effort")) {
        _effort.value = settings.str("effort").orEmpty()
    }
    if (planSelectionRevision.get() == submitted.third) {
        when (settings.o("collaborationMode").str("mode")) {
            "plan", "default" -> {
                _planMode.value = settings.o("collaborationMode").str("mode") == "plan"
            }
        }
    }
}

internal suspend fun CodexChatBackend.resolveRustTurnControls(
        mode: String,
        forTurn: Boolean,
        model: String? = null,
        effort: String? = null,
        planMode: Boolean? = null
    ) : Result<ResolvedCodexTurnControls> =
    // Native inheritance with no collaboration override has no parameters
    // to translate. Omit them instead of making an empty mapping RPC.
    if (mode == "inherit" && (!forTurn || planMode == null)) {
        Result.success(ResolvedCodexTurnControls(JsonObject(emptyMap()), null))
    } else RustPermissionManager.codexPermissionParams(
        application, mode, forTurn, model, effort, planMode == true
    ).mapCatching { result ->
        ResolvedCodexTurnControls(
            params = Json.parseToJsonElement(result.params.toString()).jsonObject,
            collaborationMode = result.collaborationMode?.let { Json.parseToJsonElement(it.toString()).jsonObject }
        )
    }

internal suspend fun CodexChatBackend.resolveRustPermissionParams(mode: String, forTurn: Boolean) : Result<Pair<JsonObject, JsonObject?>> =
    resolveRustTurnControls(mode, forTurn).map { it.params to it.collaborationMode }

internal fun CodexChatBackend.setPermissionModeImpl(mode: String, expectedConversationId: String?) {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
    if (expectedConversationId != null && conv.id != expectedConversationId) return
    if (mode == "inherit") sessionPermissionChoices.remove(conv.id)
    else if (mode in CodexPreferences.MODES) sessionPermissionChoices[conv.id] = ScopedNativePermission(mode, permissionScope(conv))
    else return
    prefs.setPermissionMode(mode)
    permissionSelectionRevision.incrementAndGet()
    requestedPermission.value = mode
}

internal suspend fun CodexChatBackend.setNativePermissionProfileImpl(id: String, expectedConversationId: String?) : Result<Unit> = runCatching {
    check(!_isStreaming.value && _queuedMessages.value.isEmpty()) { application.getString(R.string.composer_codex_queue) }
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
        ?: error(application.getString(R.string.composer_codex_open))
    check(expectedConversationId == null || conv.id == expectedConversationId) { application.getString(R.string.composer_codex_moved) }
    val selectionRevision = permissionSelectionRevision.incrementAndGet()
    val validation = conv.id to selectionRevision
    validatingPermission = validation
    try {
        val binding = client.captureLocalBinding(conv.id.takeIf { it in created })
        val scope = permissionScope(conv)
        if (binding != null) check(scope.generation == binding.generation) { application.getString(R.string.composer_codex_service) }
        val profile = nativePolicy(binding).getOrThrow().profiles?.singleOrNull { it.id == id && it.allowed }
            ?: error(application.getString(R.string.composer_codex_blocked))
        val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
            ?: error(application.getString(R.string.composer_codex_changed))
        check(permissionScope(current) == scope) { application.getString(R.string.composer_codex_mismatch) }
        check(!_isStreaming.value && _queuedMessages.value.isEmpty()) { application.getString(R.string.composer_codex_queue) }
        check(permissionSelectionRevision.get() == selectionRevision) { application.getString(R.string.composer_codex_newer) }
        val mode = CodexPreferences.nativeMode(profile.id)
        sessionPermissionChoices[conv.id] = ScopedNativePermission(mode, scope)
        prefs.setPermissionMode(mode)
        requestedPermission.value = mode
    } finally {
        if (validatingPermission == validation) validatingPermission = null
    }
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
