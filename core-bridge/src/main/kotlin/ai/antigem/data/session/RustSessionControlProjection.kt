package ai.antigem.data.session

import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentContextUsage
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.domain.model.AiModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun SessionSnapshot.projectChatControls(
    connection: AgentConnection, models: List<AiModel>, selectedModelId: String,
): AgentChatControls {
    val provider = key.provider
    val commandsKey = if (provider == ProviderId.ACP) "availableCommands" else "slashCommands"
    val commands = ((nativeExt as? JsonObject)?.get(commandsKey) as? JsonArray)
        ?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            AgentControlChoice(
                id = name,
                label = name,
                description = (obj["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                argumentHint = ((obj["argumentHint"] ?: (obj["input"] as? JsonObject)?.get("hint")) as? JsonPrimitive)
                    ?.contentOrNull.orEmpty(),
            )
        }
        .orEmpty()
    val ctx = if (contextState.maxTokens > 0L) {
        AgentContextUsage(used = contextState.usedTokens, limit = contextState.maxTokens)
    } else null
    return AgentChatControls(
        conversationId = key.conversationId,
        connection = connection,
        models = models,
        modelId = selectedModelId,
        options = if (provider == ProviderId.ACP) acpSessionOptions().map { it.control }
            else configOptions.map { it.toAgentControl() },
        context = ctx,
        commands = commands,
        approval = if (provider == ProviderId.ACP) pendingApprovals.firstNotNullOfOrNull { it.toAcpPermission() }
            else pendingApprovals.firstOrNull()?.toAgentApproval(),
        canSteer = runState.phase == RunPhase.RUNNING,
        canSend = runState.phase != RunPhase.CANCELLING,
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
