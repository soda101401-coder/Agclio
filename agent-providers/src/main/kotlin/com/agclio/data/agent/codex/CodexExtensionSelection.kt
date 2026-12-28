package com.agclio.data.agent.codex

import com.agclio.data.remote.SlashCommandItem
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
