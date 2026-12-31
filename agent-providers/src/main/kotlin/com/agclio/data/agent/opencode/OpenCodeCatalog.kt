package com.agclio.data.agent.opencode

import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.remote.SlashCommandItem
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

internal data class OpenCodeCatalog(
    val models: List<AiModel> = emptyList(),
    val variants: Map<String, List<String>> = emptyMap(),
    val speedBases: Map<String, String> = emptyMap(),
    val agents: List<AgentControlChoice> = emptyList(),
    val connected: List<String> = emptyList(),
    val native: com.agclio.data.session.ProviderControlCatalog? = null,
)

internal fun readOpenCodeCatalog(catalog: com.agclio.data.session.ProviderControlCatalog): OpenCodeCatalog {
    val options=catalog.configOptions.associateBy { it.id }
    val variants=mutableMapOf<String,List<String>>()
    val speeds=mutableMapOf<String,String>()
    val models=checkNotNull(options["model"]) { "OpenCode 模型目录格式异常。" }.choices.mapNotNull { row ->
        val raw=row.obj(); val key=raw.str("id")?:return@mapNotNull null
        val name=raw.str("label")?:key; val providerName=raw.str("providerLabel")?:raw.str("provider")?:""
        variants[key]=raw.a("variants").orEmpty().mapNotNull{ (it as? JsonPrimitive)?.content }.distinct()
        raw.str("speedBase")?.let { speeds[key]=it }
        AiModel(id=key,displayName=name,key=key,baseName=providerName,description=providerName,
            family=when { key.contains("claude",true)->ModelFamily.CLAUDE;key.contains("gemini",true)->ModelFamily.GEMINI;else->ModelFamily.OTHER },
            isDefault=raw.bool("isDefault")==true,supportsThinking=raw.bool("supportsThinking")==true,supportsImages=raw.bool("supportsImages"))
    }.distinctBy(AiModel::id).sortedWith(compareBy({!it.isDefault},{it.baseName.lowercase()},{it.displayName.lowercase()}))
    val agents=options["agent"]?.choices.orEmpty().mapNotNull{ val row=it.obj(); val id=row.str("id")?:return@mapNotNull null;AgentControlChoice(id,row.str("label")?:id,row.str("description").orEmpty()) }
    val connected=catalog.nativeExt.obj().a("connectedProviders").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
    return OpenCodeCatalog(models,variants,speeds,agents,connected,catalog)
}

/** The native server calls these variants; the shared composer presents them as reasoning. */
internal fun openCodeChatVariantControl(variants: List<String>, selected: String?): AgentControl? =
    variants.takeIf { it.isNotEmpty() }?.let {
        AgentControl("reasoning", "模型变体", selected ?: "default-model-variant",
            listOf(AgentControlChoice("default-model-variant", "默认")) + it.map { id -> AgentControlChoice(id, id) },
            category = "thought_level")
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
