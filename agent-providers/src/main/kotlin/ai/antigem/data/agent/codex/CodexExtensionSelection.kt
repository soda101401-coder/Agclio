package ai.antigem.data.agent.codex

import ai.antigem.data.remote.SlashCommandItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Codex's own linked tool mentions and structured UserInput, not app slash commands. */
object CodexExtensionSelection {
    private val namePattern = Regex("[A-Za-z0-9_:-]+")
    private val pluginPattern = Regex("[A-Za-z0-9_.-]+@[A-Za-z0-9_.-]+")
    private val linkPattern = Regex("\\[\\$([A-Za-z0-9_:-]+)]\\(([^)\\r\\n]+)\\)")

    fun validName(name: String): Boolean = namePattern.matches(name)
    fun validPluginId(id: String): Boolean = pluginPattern.matches(id)
    private fun validSkillPath(path: String) =
        path.startsWith("/") && path.endsWith("/SKILL.md") && path.none { it == ')' || it == '\r' || it == '\n' }

    fun selection(item: SlashCommandItem): String? {
        val name = item.name.replace(Regex("[^A-Za-z0-9_:-]"), "-").takeIf { it.isNotBlank() } ?: return null
        val link = when (item.type) {
            "skill" -> item.path.takeIf(::validSkillPath)?.let { "[\$$name](skill://$it)" }
            "plugin" -> item.path.takeIf { it.startsWith("plugin://") && validPluginId(it.removePrefix("plugin://")) }
                ?.let { "[\$$name]($it)" }
            "mcp" -> item.path.takeIf(::validName)?.let { "\$$it" }
            else -> null
        } ?: return null
        return if (item.type in setOf("skill", "plugin") && item.argumentHint.isNotBlank()) "$link ${item.argumentHint}" else link
    }

    /** Old app plugin identifiers are not interchangeable with Codex native plugin IDs. */
    fun promptBinding(command: ai.antigem.data.remote.CustomSlashCommand, items: List<SlashCommandItem>): String {
        val plugin = command.pluginId.trim()
        val skill = command.skill.trim()
        val links = mutableListOf<String>()
        if (plugin.isNotBlank()) {
            require(validPluginId(plugin)) { "提示词 /${command.name} 的旧插件 ID 不属于 Codex，请在提示词设置中改为原生插件 ID。" }
            links += "[\$" + plugin.substringBefore('@').replace('.', '-') + "](plugin://$plugin)"
        }
        if (skill.isNotBlank()) {
            val matching = items.filter { it.type == "skill" && (it.name == skill || it.path == skill) &&
                (plugin.isBlank() || it.pluginName == plugin) }
            val item = matching.singleOrNull()
            if (item != null) links += requireNotNull(selection(item.copy(argumentHint = "")))
            else {
                require(validSkillPath(skill)) { "提示词 /${command.name} 的 Skill 无法唯一匹配，请选择原生 Skill 路径。" }
                links += "[\$skill](skill://$skill)"
            }
        }
        return links.joinToString(" ")
    }

    fun inputs(text: String): List<JsonObject> = linkPattern.findAll(text).mapNotNull { match ->
        val name = match.groupValues[1]
        val path = match.groupValues[2]
        when {
            path.startsWith("skill://") && validSkillPath(path.removePrefix("skill://")) ->
                buildJsonObject { put("type", "skill"); put("name", name); put("path", path.removePrefix("skill://")) }
            path.startsWith("plugin://") && validPluginId(path.removePrefix("plugin://")) ->
                buildJsonObject { put("type", "mention"); put("name", name); put("path", path) }
            else -> null
        }
    }.distinct().toList()
}
