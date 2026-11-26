package ai.antigem.ui.browser

import ai.antigem.data.remote.SlashCommandItem

/** Browser-extension specific prompt guide and `/plu` suggestions wired into DataUiBridge. */
object BrowserPromptHooks {
    private fun enabledPlugin(id: String): BrowserExtension? =
        BrowserExtensionManager.instance.extensions.firstOrNull { it.isEnabled && it.id.equals(id, ignoreCase = true) }

    fun pluginGuide(pluginId: String, skillName: String?): String? {
        val plugin = enabledPlugin(pluginId) ?: return null
        val server = BrowserExtensionManager.instance.mcpServerName(plugin.id)
        val lines = mutableListOf<String>()
        val skill = skillName?.let { name -> plugin.skills.firstOrNull { it.name == name } }
        if (skill != null) {
            val name = skill.name
            lines += "The user wants you to use the custom AntiGem plugin \"${plugin.name}\" (id: ${plugin.id}) and its skill \"$name\"."
            lines += "- Read the skill file fully before acting: ${skill.path}"
            skill.detailDir?.let { lines += "- Its detail files are in $it/ — open them only when the skill refers to them." }
            lines += "- If you cannot read that file but have the MCP server \"$server\", call its get_skill tool with name \"$name\" instead."
        } else {
            lines += "The user wants you to use the custom AntiGem plugin \"${plugin.name}\" (id: ${plugin.id})" + (if (plugin.description.isNotBlank()) ": ${plugin.description}" else ".")
            val skills = plugin.skills.map { it.name }
            val skillsDir = plugin.skills.firstOrNull()?.path?.substringBeforeLast('/')
            if (skillsDir != null) lines += "- Its skills (guides) are in $skillsDir/: ${skills.take(30).joinToString(", ")}${if (skills.size > 30) ", …" else ""}. Read the one that matches the task before acting."
        }
        lines += if (plugin.toolCount > 0) {
            "- The plugin's own tools come from the MCP server \"$server\". Check whether the task depends on them. If it does and you don't have that server's tools, stop and ask the user to enable it in MCP settings → Custom AntiGem Plugin MCP. If it doesn't, do the task with the tools you already have."
        } else {
            "- This plugin has no tools of its own: follow its instructions with the tools you already have."
        }
        val others = BrowserExtensionManager.instance.extensions.filter { it.isEnabled && it.id != plugin.id && it.skills.isNotEmpty() }
        if (others.isNotEmpty()) {
            val listed = others.take(10).joinToString("; ") { other -> "${other.id} (${other.skills.first().path.substringBeforeLast('/')}/)" }
            lines += "- If this plugin depends on another custom AntiGem plugin, also read that plugin's matching skill before using it. Other installed plugins with skills: $listed${if (others.size > 10) "; …" else ""}."
        }
        return lines.joinToString("\n")
    }

    fun pluginSuggestions(afterExt: String): List<SlashCommandItem> {
        val plugins = BrowserExtensionManager.instance.extensions.filter { it.isEnabled && (it.toolCount > 0 || it.skillCount > 0) }
        val colon = afterExt.indexOf(':')
        if (colon < 0) {
            return plugins.filter { afterExt.isBlank() || it.id.contains(afterExt, true) || it.name.contains(afterExt, true) || it.folderName.contains(afterExt, true) }
                .map { p ->
                    val counts = listOfNotNull("${p.toolCount} tools".takeIf { p.toolCount > 0 }, "${p.skillCount} skills".takeIf { p.skillCount > 0 }).joinToString(" · ")
                    SlashCommandItem(p.id, if (p.skillCount > 0) "/plu:${p.id}:" else "/plu:${p.id}", listOf(p.name, counts, p.description).filter { it.isNotBlank() }.joinToString(" · "), "plugin", path = p.iconPath)
                }
        }
        val plugin = plugins.firstOrNull { it.id.equals(afterExt.substring(0, colon), ignoreCase = true) } ?: return emptyList()
        val query = afterExt.substring(colon + 1)
        val whole = SlashCommandItem(plugin.id, "/plu:${plugin.id}", "Use ${plugin.name} without a specific skill", "plugin", path = plugin.iconPath)
        val skills = plugin.skills
            .filter { query.isBlank() || it.name.contains(query, true) || it.title.contains(query, true) || it.description.contains(query, true) }
            .map { SlashCommandItem(it.name, "/plu:${plugin.id}:${it.name}", it.description.ifBlank { it.title }, "plugin", pluginName = plugin.name, path = plugin.iconPath) }
        return if (query.isBlank()) listOf(whole) + skills else skills
    }
}
