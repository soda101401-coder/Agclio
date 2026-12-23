package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

internal data class OpenCodeCatalog(
    val models: List<AiModel> = emptyList(),
    val variants: Map<String, List<String>> = emptyMap(),
    val speedBases: Map<String, String> = emptyMap(),
    val agents: List<AgentControlChoice> = emptyList(),
    val connected: List<String> = emptyList(),
)

internal fun readOpenCodeCatalog(
    modelResponse: JsonElement,
    defaultResponse: JsonElement? = null,
    agentsResponse: JsonElement? = null,
    providerResponse: JsonElement? = null,
    integrationResponse: JsonElement? = null,
): OpenCodeCatalog {
    val modelRows = modelResponse.obj().a("data") ?: error("OpenCode 模型目录格式异常。")
    val providerNames = providerResponse.obj().a("data").orEmpty().mapNotNull { row ->
        val raw = row.obj()
        val key = raw.str("id") ?: return@mapNotNull null
        key to (raw.str("name") ?: key)
    }.toMap()
    val default = defaultResponse.obj().o("data")
    val defaultId = default.str("providerID")?.let { provider -> default.str("id")?.let { "$provider/$it" } }
    val variants = mutableMapOf<String, List<String>>()
    val speeds = mutableMapOf<String, String>()
    val models = modelRows.mapNotNull { row ->
        val raw = row.obj() ?: return@mapNotNull null
        if ((raw.str("type") ?: "chat") != "chat" || raw.bool("enabled") == false || raw.str("status") == "deprecated")
            return@mapNotNull null
        val provider = raw.str("providerID") ?: return@mapNotNull null
        val id = raw.str("id") ?: return@mapNotNull null
        val key = "$provider/$id"
        val name = raw.str("name") ?: id
        val providerName = providerNames[provider] ?: provider
        variants[key] = raw.a("variants").orEmpty().mapNotNull { it.obj().str("id") }.distinct()
        raw.o("experimental").o("speed").str("base")?.let { speeds[key] = "$provider/$it" }
        val capability = raw.o("capabilities")
        AiModel(
            id = key, displayName = name, key = key, baseName = providerName, description = providerName,
            family = when {
                key.contains("claude", true) -> ModelFamily.CLAUDE
                key.contains("gemini", true) -> ModelFamily.GEMINI
                else -> ModelFamily.OTHER
            },
            isDefault = key == defaultId,
            supportsThinking = capability.bool("reasoning") == true || raw.o("compatibility").str("reasoningField") != null,
            supportsImages = capability.a("input")?.any { (it as? JsonPrimitive)?.content?.startsWith("image") == true },
        )
    }.distinctBy(AiModel::id).sortedWith(compareBy({ !it.isDefault }, { it.baseName.lowercase() }, { it.displayName.lowercase() }))
    val agents = agentsResponse.obj().a("data").orEmpty().mapNotNull { row ->
        val obj = row.obj() ?: return@mapNotNull null
        if (obj.bool("hidden") == true || obj.str("mode") == "subagent") return@mapNotNull null
        val id = obj.str("id") ?: return@mapNotNull null
        AgentControlChoice(id, obj.str("name") ?: id, obj.str("description").orEmpty())
    }
    val connected = integrationResponse.obj().a("data").orEmpty().mapNotNull { row ->
        val obj = row.obj() ?: return@mapNotNull null
        if (obj.a("connections").orEmpty().isEmpty()) null else obj.str("name") ?: obj.str("id")
    }
    return OpenCodeCatalog(models, variants, speeds, agents, connected)
}

internal fun readNativeOpenCodeCommands(commands: JsonElement, skills: JsonElement?): List<SlashCommandItem> {
    val native = commands.obj().a("data") ?: error("OpenCode 未返回命令目录。")
    val commandItems = native.mapNotNull { node ->
        val obj = node.obj()
        val name = obj.str("name")?.removePrefix("/") ?: return@mapNotNull null
        SlashCommandItem(name, "/$name", obj.str("description").orEmpty(), type = "command")
    }
    val skillItems = skills.obj().a("data").orEmpty().mapNotNull { node ->
        val obj = node.obj()
        val id = obj.str("id") ?: return@mapNotNull null
        SlashCommandItem(id, "/$id", obj.str("description").orEmpty().lineSequence().firstOrNull().orEmpty(), type = "skill")
    }
    return (commandItems + skillItems).distinctBy(SlashCommandItem::command)
}
