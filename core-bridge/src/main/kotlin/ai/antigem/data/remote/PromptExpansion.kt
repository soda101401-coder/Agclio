package ai.antigem.data.remote

/**
 * Turns custom slash commands into instructions for the model when a message is sent.
 * Each expansion is wrapped in an `<antigem-expansion command="…">` block; [collapse] puts the command back for
 * display, so the chat shows what the user typed even after the history is reloaded from the backend.
 */
object PromptExpansion {
    private const val TAG = "antigem-expansion"
    private val TOKEN = Regex("(?<=^|\\s)/([A-Za-z0-9][A-Za-z0-9_-]{0,47})(?=\\s|$)")
    private val BLOCK = Regex("<$TAG command=\"([^\"]*)\">[\\s\\S]*?</$TAG>")

    fun needsCatalog(text: String): Boolean =
        text.contains('/') && CustomSlashCommands.catalog == null && TOKEN.containsMatchIn(text)

    /** A leading advertised native command owns its entire argument string. */
    fun expand(text: String, nativeCommands: Collection<String> = emptyList(),
        findCommand: (String) -> CustomSlashCommand? = CustomSlashCommands::find,
        binding: ((CustomSlashCommand) -> String)? = null): String {
        if (!text.contains('/')) return text
        val leading = text.trimStart().takeWhile { !it.isWhitespace() }
        if (leading.startsWith("/") && nativeCommands.any { it.removePrefix("/").equals(leading.removePrefix("/"), ignoreCase = true) })
            return text
        val out = StringBuilder()
        var last = 0
        for (match in TOKEN.findAll(text)) {
            if (match.range.first < last) continue
            val token = match.groupValues[1]
            val command = findCommand(token) ?: continue
            out.append(text, last, match.range.first)
            val extension = binding?.invoke(command).orEmpty()
            val expansion = listOf(extension, command.expansion).filter { it.isNotBlank() }.joinToString("\n")
            if (binding != null) require(expansion.isNotBlank()) { "提示词 /$token 缺少当前 Agent 可用的内容或插件绑定。" }
            if (expansion.contains("\$ARGUMENTS")) {
                val args = text.substring(match.range.last + 1).trim()
                val body = expansion.replace("\$ARGUMENTS", args)
                out.append(block(if (args.isEmpty()) match.value else "${match.value} $args", body))
                return out.toString()
            }
            out.append(block(match.value, expansion))
            last = match.range.last + 1
        }
        if (last == 0) return text
        return out.append(text, last, text.length).toString()
    }

    fun commandRanges(text: String): List<IntRange> {
        if (!text.contains('/')) return emptyList()
        return TOKEN.findAll(text).filter { match ->
            CustomSlashCommands.find(match.groupValues[1]) != null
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

    fun hidden(body: String) = block("", body.replace("</$TAG>", "</$TAG\u2060>"))

    fun labeled(label: String, body: String) = block(label, body.replace("</$TAG>", "</$TAG\u2060>"))

    fun baseSlashItems(): List<SlashCommandItem> = CustomSlashCommands.slashItems()

    suspend fun expandViaRust(
        rawText: String,
        profile: String = "default",
        provider: String? = null,
        conversationId: String? = null,
        isFirstTurn: Boolean = false,
        memorySnippets: List<String> = emptyList(),
    ): ai.antigem.data.session.ExpandPromptResponse? {
        if (rawText.isBlank()) return null
        val rustReady = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
            ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Running
        if (!rustReady) return null
        return ai.antigem.data.session.AgclioV2ServicesClient.forSharedBridge().expandPrompt(
            request = ai.antigem.data.session.ExpandPromptRequest(
                profile = profile,
                provider = provider,
                conversationId = conversationId,
                rawText = rawText,
                isFirstTurn = isFirstTurn,
                memorySnippets = memorySnippets,
            ),
            profile = profile,
        ).getOrNull()
    }

    private fun escape(value: String) = value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unescape(value: String) = value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
}
