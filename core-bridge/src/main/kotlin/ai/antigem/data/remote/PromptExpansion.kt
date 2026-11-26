package ai.antigem.data.remote

/**
 * Turns `/plu:<plugin>[:<skill>]` and custom slash commands into instructions for the model when a message is sent.
 * Each expansion is wrapped in an `<antigem-expansion command="…">` block; [collapse] puts the command back for
 * display, so the chat shows what the user typed even after the history is reloaded from the backend.
 */
object PromptExpansion {
    private const val TAG = "antigem-expansion"
    private val TOKEN = Regex("(?<=^|\\s)/(plu:[A-Za-z0-9_-]+(?::[A-Za-z0-9._-]*)?|[A-Za-z0-9][A-Za-z0-9_-]{0,47})(?=\\s|$)")
    private val BLOCK = Regex("<$TAG command=\"([^\"]*)\">[\\s\\S]*?</$TAG>")

    fun expand(text: String): String {
        if (!text.contains('/')) return text
        val out = StringBuilder()
        var last = 0
        for (match in TOKEN.findAll(text)) {
            if (match.range.first < last) continue
            val token = match.groupValues[1]
            if (token.startsWith("plu:")) {
                val parts = token.removePrefix("plu:").split(':')
                val skill = parts.getOrNull(1)?.ifBlank { null }
                val guide = DataUiBridge.pluginGuide(parts[0], skill) ?: continue
                out.append(text, last, match.range.first).append(block(if (skill == null) "/plu:${parts[0]}" else match.value, guide))
                last = match.range.last + 1
                continue
            }
            val command = CustomSlashCommands.find(token) ?: continue
            out.append(text, last, match.range.first)
            val plugin = command.pluginId.takeIf { it.isNotBlank() }?.let { DataUiBridge.pluginGuide(it, command.skill.ifBlank { null }) }
            if (command.expansion.contains("\$ARGUMENTS")) {
                val args = text.substring(match.range.last + 1).trim()
                val body = listOfNotNull(plugin, command.expansion.replace("\$ARGUMENTS", args)).joinToString("\n\n")
                out.append(block(if (args.isEmpty()) match.value else "${match.value} $args", body))
                return out.toString()
            }
            out.append(block(match.value, listOfNotNull(plugin, command.expansion.takeIf { it.isNotBlank() }).joinToString("\n\n")))
            last = match.range.last + 1
        }
        if (last == 0) return text
        return out.append(text, last, text.length).toString()
    }

    fun commandRanges(text: String): List<IntRange> {
        if (!text.contains('/')) return emptyList()
        return TOKEN.findAll(text).filter { match ->
            val token = match.groupValues[1]
            if (token.startsWith("plu:")) DataUiBridge.pluginExists(token.removePrefix("plu:").substringBefore(':'))
            else CustomSlashCommands.find(token) != null
        }.map { it.range }.toList()
    }

    fun collapse(text: String): String =
        if (!text.contains("<$TAG ")) text else BLOCK.replace(text) { unescape(it.groupValues[1]) }

    private val ATTACHED_FILES = Regex("<attached-files>[\\s\\S]*?</attached-files>")

    fun cleanTitle(title: String): String {
        if (!title.contains("<$TAG") && !title.contains("<attached-files>")) return title
        return collapse(title)
            .replace(ATTACHED_FILES, "")
            .substringBefore("<$TAG")
            .substringBefore("<attached-files>")
            .trim()
    }

    private fun block(command: String, body: String) = "<$TAG command=\"${escape(command)}\">\n$body\n</$TAG>"

    fun hidden(body: String) = block("", body)

    fun labeled(label: String, body: String) = block(label, body.replace("</$TAG>", "</$TAG\u2060>"))

    fun pluginSuggestions(afterExt: String): List<SlashCommandItem> = DataUiBridge.pluginSuggestions(afterExt)

    fun baseSlashItems(): List<SlashCommandItem> =
        listOf(SlashCommandItem("plu", "/plu:", "Use a custom AntiGem plugin and its skills", "plugin")) +
            CustomSlashCommands.slashItems()

    private fun escape(value: String) = value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unescape(value: String) = value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
}
