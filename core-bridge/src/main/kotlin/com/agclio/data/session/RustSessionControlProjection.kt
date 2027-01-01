package com.agclio.data.session

import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.AgentContextUsage
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlTransition
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.agent.AgentControlChoice
import com.agclio.domain.model.AiModel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** The choice ID is presentation identity; its value is the native wire JSON. */
internal fun ConfigOption.nativeComposerChoiceValue(choiceId:String):JsonElement? {
    val rows=choices.flatMap { entry->(entry as? JsonObject)?.get("options")?.let{it as? JsonArray}?.toList()?:listOf(entry) }
    for(row in rows){
        when(row){
            is JsonObject->{
                val id=(row["id"] as? JsonPrimitive)?.contentOrNull?: (row["value"] as? JsonPrimitive)?.contentOrNull
                if(id==choiceId)return if(row.containsKey("value"))row["value"] else row["id"]
            }
            is JsonPrimitive->if(row.contentOrNull==choiceId)return row
            else->Unit
        }
    }
    val bool=controlType.equals("boolean",true)||(controlType.isNullOrBlank()&&(value as? JsonPrimitive)?.let{!it.isString&&it.booleanOrNull!=null}==true)
    return if(rows.isEmpty()&&bool)when(choiceId){"true"->JsonPrimitive(true);"false"->JsonPrimitive(false);else->null}else null
}

internal fun SessionSnapshot.canSteerNow(
    capabilities: ProviderCapabilities? = null,
): Boolean {
    if (key.provider == ProviderId.PASEO || runState.phase != RunPhase.RUNNING ||
        (key.provider == ProviderId.CODEX && runState.activeTurnId.isNullOrBlank())) return false
    val current = capabilities?.takeIf { it.provider == key.provider }
    if (key.provider == ProviderId.ACP) {
        val ext = nativeExt as? JsonObject
        val explicit = (ext?.get("canSteer") as? JsonPrimitive)?.booleanOrNull
            ?: (ext?.get("supportsSteering") as? JsonPrimitive)?.booleanOrNull
            ?: (ext?.get("supportsSteeringExtension") as? JsonPrimitive)?.booleanOrNull
        return explicit ?: (current?.supportsSteer == true)
    }
    return current?.supportsSteer ?: when (key.provider) {
        ProviderId.CODEX, ProviderId.CLAUDE, ProviderId.AGY -> true
        ProviderId.OPENCODE, ProviderId.DSH, ProviderId.ACP, ProviderId.PASEO -> false
    }
}

internal fun SessionSnapshot.canQueueNow(
    capabilities: ProviderCapabilities? = null,
): Boolean {
    if (key.provider == ProviderId.PASEO) return false // retired, decode-only
    val waitingCodex = key.provider == ProviderId.CODEX && runState.phase == RunPhase.WAITING_APPROVAL &&
        !runState.activeTurnId.isNullOrBlank()
    if (runState.phase != RunPhase.RUNNING && !waitingCodex) return false
    val current = capabilities?.takeIf { it.provider == key.provider }
    return current?.supportsQueue ?: when (key.provider) {
        ProviderId.CODEX, ProviderId.CLAUDE,
        ProviderId.OPENCODE, ProviderId.AGY, ProviderId.DSH -> true
        ProviderId.ACP, ProviderId.PASEO -> false
    }
}

/** ACP has no standard compact RPC; only a live native argument-free command may be sent. */
fun AgentChatControls?.offersAcpContextCompact(conversationId: String): Boolean =
    this?.takeIf { it.conversationId == conversationId && it.connection == AgentConnection.READY && it.canSend }
        ?.commands?.singleOrNull { it.id.equals("compact", ignoreCase = true) }
        ?.argumentHint?.isBlank() == true

/** Native Claude deferred intent and explicit refusal, never an observed selection. */
private fun SessionSnapshot.projectClaudeControl(option: ConfigOption): AgentControl {
    val control = option.toAgentControl()
    val subtype = when (option.id) {
        "model" -> "set_model"
        "permission_mode" -> "set_permission_mode"
        "thinking_budget" -> "set_max_thinking_tokens"
        "effort", "fast_mode", "ultracode" -> "apply_flag_settings"
        else -> return control
    }
    val ext = nativeExt as? JsonObject ?: return control
    fun target(request: JsonObject?): String? {
        val value = when (option.id) {
            "model" -> request?.get("model")
            "permission_mode" -> request?.get("mode")
            "thinking_budget" -> request?.get("max_thinking_tokens")
            "effort" -> (request?.get("settings") as? JsonObject)?.get("effortLevel")
            "ultracode" -> (request?.get("settings") as? JsonObject)?.get("ultracode")
            "fast_mode" -> ((request?.get("settings") as? JsonObject)?.get("fastMode") as? JsonPrimitive)
                ?.booleanOrNull?.let { JsonPrimitive(if (it) "on" else "off") }
            else -> null
        } ?: return null
        return control.choices.firstOrNull { option.nativeComposerChoiceValue(it.id) == value }?.id
            ?: (value as? JsonPrimitive)?.contentOrNull
    }
    val pending = (ext["pendingConfig"] as? JsonObject)?.get(subtype) as? JsonObject
    target(pending)?.let {
        return control.copy(transition = AgentControlTransition(it, AgentControlWriteState.PreparedForNextTurn))
    }
    val rejected = (ext["pendingConfigRejected"] as? JsonObject)?.get(subtype) as? JsonObject
    val rejectedTarget = target(rejected?.get("request") as? JsonObject)
    val reason = (rejected?.get("error") as? JsonPrimitive)?.contentOrNull
    if(rejectedTarget!=null && reason!=null) return control.copy(transition = AgentControlTransition(rejectedTarget, AgentControlWriteState.Rejected(reason)))
    // Native void ACK accepted a preference for a later request, never replay it.
    if(option.id=="effort" || option.id=="ultracode") {
        val accepted=(ext["acceptedConfig"] as? JsonObject)?.get(subtype) as? JsonObject
        target(accepted)?.let { return control.copy(transition=AgentControlTransition(it,AgentControlWriteState.PreparedForNextTurn)) }
    }
    return control
}

/** Offline requested settings are not the last native-observed selection. */
internal fun SessionSnapshot.pendingCodexModel(): String? {
    if (key.provider != ProviderId.CODEX) return null
    canonicalMeta.controlTransitions?.let { transitions ->
        return transitions.firstOrNull { it.controlId == "model" && it.state == "preparedForNextTurn" }?.targetChoiceId
    }
    return (((nativeExt as? JsonObject)?.get("pendingConfig") as? JsonObject)?.get("model") as? JsonPrimitive)?.contentOrNull
}

/** Native requirements use kebab-case; the observed sandbox policy type uses camelCase. */
private fun codexSandboxMode(value: JsonElement?): String? {
    val raw = ((value as? JsonObject)?.get("type") ?: value) as? JsonPrimitive
    return when (raw?.contentOrNull) {
        "readOnly", "read-only" -> "read-only"
        "workspaceWrite", "workspace-write" -> "workspace-write"
        "dangerFullAccess", "danger-full-access" -> "danger-full-access"
        else -> raw?.contentOrNull
    }
}

private fun SessionSnapshot.projectCodexPendingControl(option: ConfigOption): AgentControl {
    val control=option.toAgentControl()
    fun choice(value: JsonElement, sandbox: Boolean = false): String? =
        control.choices.firstOrNull { row ->
            val native = option.nativeComposerChoiceValue(row.id)
            native == value || (sandbox && codexSandboxMode(value)?.let { it == codexSandboxMode(native) } == true)
        }?.id
    // Preserve confirmed native settings, including policies stored before
    // catalog choices were canonicalized. Do not infer a selection from intent.
    val observed = if (option.id == "sandboxMode") control.copy(
        selectedId = choice(option.value, sandbox = true) ?: control.selectedId
    ) else control
    val pending=(nativeExt as? JsonObject)?.get("pendingConfig") as? JsonObject ?: return observed
    val value = when (option.id) {
        "model" -> pending["model"]
        "effort" -> pending["effort"] ?: pending["reasoningEffort"]
        "collaborationMode" -> (pending["collaborationMode"] as? JsonObject)?.get("mode")
        "permissionProfile" -> pending["permissions"]
        "sandboxMode" -> pending["sandboxPolicy"] ?: pending["sandboxMode"] ?: pending["sandbox"]
        "approvalPolicy" -> pending["approvalPolicy"]
        "serviceTier" -> pending["serviceTier"]
        "approvalsReviewer" -> pending["approvalsReviewer"]
        else -> null
    } ?: return observed
    val target = choice(value, sandbox = option.id == "sandboxMode")
        ?: (if (option.id == "sandboxMode") codexSandboxMode(value) else (value as? JsonPrimitive)?.contentOrNull)
        ?: return observed
    return observed.copy(transition=AgentControlTransition(target,AgentControlWriteState.PreparedForNextTurn))
}

/** OpenCode and ACP stage writes in the same durable nativeExt ledger.
 * Show intent after reopening without replacing the native-observed selection. */
private fun SessionSnapshot.projectOpenCodePendingControl(option: ConfigOption): AgentControl {
    val control = option.toAgentControl()
    val pending = (nativeExt as? JsonObject)?.get("pendingConfig") as? JsonObject ?: return control
    val field = when (option.id) {
        "model", "agent", "variant" -> option.id
        "permission" -> "permissionMode"
        else -> return control
    }
    if (field == "variant") {
        val pendingModel = (pending["model"] as? JsonPrimitive)?.contentOrNull
        val nativeModel = (configOptions.firstOrNull { it.id == "model" }?.value as? JsonPrimitive)?.contentOrNull
        // A future model's variant is not a choice on the currently observed model.
        if (pendingModel != null && pendingModel != nativeModel) return control
    }
    val raw = pending[field] ?: return control
    val target = if (field == "variant" && raw == JsonPrimitive("")) kotlinx.serialization.json.JsonNull else raw
    val choice = control.choices.firstOrNull { option.nativeComposerChoiceValue(it.id) == target }?.id
        ?: (target as? JsonPrimitive)?.contentOrNull ?: if (field == "variant" && target == kotlinx.serialization.json.JsonNull) "default" else return control
    return control.copy(transition = AgentControlTransition(choice, AgentControlWriteState.PreparedForNextTurn))
}

private fun SessionSnapshot.projectAcpPendingControl(control: AgentControl): AgentControl {
    val pending = (nativeExt as? JsonObject)?.get("pendingConfig") as? JsonObject ?: return control
    val raw = when (control.id) {
        "session/set_model" -> pending["modelId"]
        "session/set_mode" -> pending["modeId"]
        else -> (pending["configOptions"] as? JsonObject)?.get(control.id)
    } ?: return control
    val choice = (raw as? JsonPrimitive)?.contentOrNull ?: return control
    return control.copy(transition = AgentControlTransition(choice, AgentControlWriteState.PreparedForNextTurn))
}

internal fun SessionSnapshot.projectChatControls(
    connection: AgentConnection,
    models: List<AiModel>,
    selectedModelId: String,
    capabilities: ProviderCapabilities? = null,
): AgentChatControls {
    val provider = key.provider
    val commands = if (slashCommands.isNotEmpty()) {
        slashCommands.map { cmd ->
            AgentControlChoice(
                id = cmd.name,
                label = cmd.name,
                description = cmd.description,
                argumentHint = cmd.argumentHint.orEmpty(),
            )
        }
    } else {
        val rawArray = ((nativeExt as? JsonObject)?.get("slashCommands") as? JsonArray)
            ?: ((nativeExt as? JsonObject)?.get("availableCommands") as? JsonArray)
        rawArray?.mapNotNull { elem ->
            when (elem) {
                is JsonPrimitive -> {
                    val name = elem.contentOrNull?.trim()?.removePrefix("/").orEmpty()
                    if (name.isEmpty()) null else AgentControlChoice(id = name, label = name)
                }
                is JsonObject -> {
                    val name = (elem["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.removePrefix("/")
                        ?: return@mapNotNull null
                    val hint = ((elem["input"] as? JsonObject)?.get("hint") as? JsonPrimitive)?.contentOrNull
                        ?: (elem["argumentHint"] as? JsonPrimitive)?.contentOrNull
                    AgentControlChoice(
                        id = name,
                        label = name,
                        description = (elem["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        argumentHint = hint.orEmpty(),
                    )
                }
                else -> null
            }
        }.orEmpty()
    }
    val ctx = if (contextState.maxTokens > 0L) {
        AgentContextUsage(used = contextState.usedTokens, limit = contextState.maxTokens)
    } else null
    return AgentChatControls(
        conversationId = key.conversationId,
        connection = connection,
        models = models,
        modelId = selectedModelId,
        options = canonicalMeta.controlTransitions?.let { projected ->
            val byId = projected.associateBy(CanonicalControlTransition::controlId)
            val base = when (provider) {
                ProviderId.ACP -> acpSessionOptions().map { it.control }
                ProviderId.CODEX -> configOptions.map { opt ->
                    val control = opt.toAgentControl()
                    if (opt.id == "sandboxMode") {
                        val normalized = control.choices.firstOrNull { row ->
                            val native = opt.nativeComposerChoiceValue(row.id)
                            native == opt.value || codexSandboxMode(opt.value)?.let { it == codexSandboxMode(native) } == true
                        }?.id
                        control.copy(selectedId = normalized ?: control.selectedId)
                    } else control
                }
                else -> configOptions.map { it.toAgentControl() }
            }
            base.map { control ->
                val tr = byId[control.id] ?: return@map control
                val writeState = if (tr.state == "rejected" && tr.reason != null) {
                    AgentControlWriteState.Rejected(tr.reason)
                } else {
                    AgentControlWriteState.PreparedForNextTurn
                }
                control.copy(transition = AgentControlTransition(tr.targetChoiceId, writeState))
            }
        } ?: when (provider) {
            ProviderId.ACP -> acpSessionOptions().map { projectAcpPendingControl(it.control) }
            ProviderId.CLAUDE -> configOptions.map { projectClaudeControl(it) }
            ProviderId.CODEX -> configOptions.map { projectCodexPendingControl(it) }
            ProviderId.OPENCODE -> configOptions.map { projectOpenCodePendingControl(it) }
            else -> configOptions.map { it.toAgentControl() }
        },
        context = ctx,
        commands = commands,
        approval = if (provider == ProviderId.ACP) pendingApprovals.firstNotNullOfOrNull { it.toAcpPermission() }
            else pendingApprovals.firstOrNull()?.toAgentApproval(),
        canSteer = provider != ProviderId.PASEO && ((runState.phase == RunPhase.RUNNING && canonicalMeta.canSteer &&
            (provider != ProviderId.CODEX || !runState.activeTurnId.isNullOrBlank())) || canSteerNow(capabilities)),
        canQueue = canQueueNow(capabilities),
        queuedCount = canonicalMeta.queuedCount.coerceAtLeast(0),
        canSend = key.provider != ProviderId.PASEO && runState.phase != RunPhase.CANCELLING,
    )
}

internal fun SessionSnapshot.projectChatModels(): Pair<List<AiModel>?, String?> {
    if (key.provider == ProviderId.ACP) {
        val option = acpSessionOptions().firstOrNull {
            it.control.semantic == AgentControlCategory.MODEL
        }?.control
        val models = option?.choices.orEmpty().map {
            AiModel(id = it.id, displayName = it.label, description = it.description)
        }
        return models to option?.selectedId.orEmpty()
    }
    val modelOption = configOptions.firstOrNull {
        it.category.equals("model", ignoreCase = true) || it.id.equals("model", ignoreCase = true)
    }
    if (modelOption != null) {
        val selected = (modelOption.value as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val parsed = modelOption.choices.mapNotNull { elem ->
            when (elem) {
                is JsonPrimitive -> elem.contentOrNull?.let { AiModel(id = it, displayName = it) }
                is JsonObject -> {
                    val id = (elem["id"] as? JsonPrimitive)?.contentOrNull
                        ?: (elem["value"] as? JsonPrimitive)?.contentOrNull
                        ?: return@mapNotNull null
                    val name = (elem["label"] as? JsonPrimitive)?.contentOrNull
                        ?: (elem["name"] as? JsonPrimitive)?.contentOrNull
                        ?: id
                    AiModel(
                        id = id,
                        displayName = name,
                        description = (elem["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    )
                }
                else -> null
            }
        }
        return parsed.takeIf { it.isNotEmpty() } to selected
    }
    return null to null
}

/** Rust catalog defaults are scoped intent, not a live session receipt. Never choose an arbitrary first model. */
internal fun ProviderControlCatalog.projectDraftModels(): Pair<List<AiModel>, String?> {
    val control = configOptions.firstOrNull { it.toAgentControl().semantic == AgentControlCategory.MODEL }
        ?.toAgentControl() ?: return emptyList<AiModel>() to null
    val models = control.choices.map { choice ->
        choice.modelVariant ?: AiModel(id = choice.id, displayName = choice.label, description = choice.description)
    }
    return models to control.selectedId?.takeIf { id -> models.any { it.id == id } }
}
