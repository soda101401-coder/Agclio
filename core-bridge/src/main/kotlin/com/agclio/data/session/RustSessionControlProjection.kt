package com.agclio.data.session

import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.AgentContextUsage
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlTransition
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.agent.AgentControlChoice
import com.agclio.domain.model.AiModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** The choice ID is presentation identity; its value is the native wire JSON. */
internal fun ConfigOption.nativeComposerChoiceValue(choiceId: String): JsonElement? {
    val rows = choices.flatMap { entry -> (entry as? JsonObject)?.get("options")?.let { it as? JsonArray }?.toList() ?: listOf(entry) }
    for (row in rows) {
        when (row) {
            is JsonObject -> {
                val id = (row["id"] as? JsonPrimitive)?.contentOrNull ?: (row["value"] as? JsonPrimitive)?.contentOrNull
                if (id == choiceId) return if (row.containsKey("value")) row["value"] else row["id"]
            }
            is JsonPrimitive -> if (row.contentOrNull == choiceId) return row
            else -> Unit
        }
    }
    val bool = controlType.equals("boolean", true) || (controlType.isNullOrBlank() && (value as? JsonPrimitive)?.let { !it.isString && it.booleanOrNull != null } == true)
    return if (rows.isEmpty() && bool) when (choiceId) { "true" -> JsonPrimitive(true); "false" -> JsonPrimitive(false); else -> null } else null
}

internal fun SessionSnapshot.canSteerNow(
    capabilities: ProviderCapabilities? = null,
): Boolean {
    if (key.provider == ProviderId.PASEO || runState.phase != RunPhase.RUNNING ||
        (key.provider == ProviderId.CODEX && runState.activeTurnId.isNullOrBlank())) return false
    val current = capabilities?.takeIf { it.provider == key.provider }
    if (key.provider == ProviderId.ACP) {
        return canonicalMeta.canSteer || (current?.supportsSteer == true)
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

/** Offline requested settings are projected exclusively from Rust canonical controlTransitions. */
internal fun SessionSnapshot.pendingCodexModel(): String? {
    if (key.provider != ProviderId.CODEX) return null
    return canonicalMeta.controlTransitions
        ?.firstOrNull { it.controlId == "model" && it.state == "preparedForNextTurn" }
        ?.targetChoiceId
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

internal fun SessionSnapshot.projectChatControls(
    connection: AgentConnection,
    models: List<AiModel>,
    selectedModelId: String,
    capabilities: ProviderCapabilities? = null,
): AgentChatControls {
    val provider = key.provider
    val commands = slashCommands.map { cmd ->
        AgentControlChoice(
            id = cmd.name,
            label = cmd.name,
            description = cmd.description,
            argumentHint = cmd.argumentHint.orEmpty(),
        )
    }
    val ctx = if (contextState.maxTokens > 0L) {
        AgentContextUsage(used = contextState.usedTokens, limit = contextState.maxTokens)
    } else null
    val transitionsById = canonicalMeta.controlTransitions.orEmpty().associateBy(CanonicalControlTransition::controlId)
    val baseOptions = when (provider) {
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
    val options = baseOptions.map { control ->
        val tr = transitionsById[control.id] ?: return@map control
        val writeState = if (tr.state == "rejected" && tr.reason != null) {
            AgentControlWriteState.Rejected(tr.reason)
        } else {
            AgentControlWriteState.PreparedForNextTurn
        }
        control.copy(transition = AgentControlTransition(tr.targetChoiceId, writeState))
    }
    return AgentChatControls(
        conversationId = key.conversationId,
        connection = connection,
        models = models,
        modelId = selectedModelId,
        options = options,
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
