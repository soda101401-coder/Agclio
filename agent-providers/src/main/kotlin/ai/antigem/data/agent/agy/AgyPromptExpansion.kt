package ai.antigem.data.agent.agy

import ai.antigem.data.remote.CustomSlashCommand
import ai.antigem.data.remote.CustomSlashCommands
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.remote.SlashCommandItem

/** AGY explicitly invokes Skills by a leading native slash command, not a Codex mention. */
object AgyPromptExpansion {
    private val leading = Regex("^/([A-Za-z0-9][A-Za-z0-9_-]{0,47})(?=\\s|$)")

    private fun custom(text: String, commands: List<SlashCommandItem>): CustomSlashCommand? {
        val trimmed = text.trimStart()
        val first = trimmed.takeWhile { !it.isWhitespace() }
        if (commands.any { it.command.equals(first, ignoreCase = true) }) return null
        return leading.find(trimmed)?.groupValues?.get(1)?.let(CustomSlashCommands::find)
    }

    fun needsPluginInventory(text: String, commands: List<SlashCommandItem>): Boolean =
        custom(text, commands)?.let { it.pluginId.isNotBlank() && it.skill.isNotBlank() } == true

    fun expand(text: String, commands: List<SlashCommandItem>,
        plugins: List<AgyNativePlugin>? = null): String {
        val command = custom(text, commands)
        if (command != null && command.skill.isNotBlank()) {
            val target = command.skill.trim().removePrefix("/")
            val plugin = command.pluginId.trim()
            val matches = commands.filter {
                it.command.removePrefix("/") == target || it.path.isNotBlank() && it.path == command.skill.trim()
            }.filter { item ->
                if (plugins != null) {
                    // ACP announces command names, not their plugin provenance. Use the
                    // owning CLI's installed inventory only for an explicit plugin binding.
                    val owners = plugins.filter { it.enabled == true &&
                        item.command.removePrefix("/") in it.components["skills"].orEmpty() }
                    if (plugin.isBlank()) true else owners.size == 1 && owners.single().name == plugin
                } else plugin.isBlank() || item.pluginName == plugin
            }
            val selected = matches.singleOrNull()
                ?: error("提示词 /" + command.name + " 的 AGY Skill 未在当前会话唯一匹配。请核对原生 Skill 名称及插件，必要时重新连接。")
            require(selected.command.startsWith("/") && selected.command.drop(1).none { it.isWhitespace() || it.isISOControl() }) {
                "AGY 未返回有效的原生命令。"
            }
            val args = text.trimStart().substringAfter(leading.find(text.trimStart())!!.value).trim()
            val body = if (command.expansion.contains("\$ARGUMENTS")) command.expansion.replace("\$ARGUMENTS", args)
                else listOf(command.expansion, args).filter { it.isNotBlank() }.joinToString("\n")
            // Keep the native slash at the very start; a synthetic wrapper would prevent execution.
            return listOf(selected.command, body).filter { it.isNotBlank() }.joinToString(" ")
        }
        return PromptExpansion.expand(text, commands.map { it.command }) { shortcut ->
            require(shortcut.pluginId.isBlank() && shortcut.skill.isBlank()) {
                "提示词 /" + shortcut.name + " 绑定了 AGY 插件或 Skill，请从消息开头使用并绑定真实的 Skill。插件本身没有通用调用命令。"
            }
            ""
        }
    }
}
