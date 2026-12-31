package com.agclio.data.remote

/**
 * Turns custom slash commands into instructions for the model when a message is sent.
 * Each expansion is wrapped in an `<antigem-expansion command="…">` block; [collapse] puts the command back for
 * display, so the chat shows what the user typed even after the history is reloaded from the backend.
 */
object PromptExpansion {
    private const val TAG = "antigem-expansion"
    private val TOKEN = Regex("(?<=^|\\s)/([A-Za-z0-9][A-Za-z0-9_-]{0,47})(?=\\s|$)")
    private val BLOCK = Regex("<$TAG command=\"([^\"]*)\">[\\s\\S]*?</$TAG>")

    fun commandRanges(text: String): List<IntRange> {
        if (!text.contains('/')) return emptyList()
        return TOKEN.findAll(text).filter { match ->
            CustomSlashCommands.find(match.groupValues[1]) != null
        }.map { it.range }.toList()
    }

    fun collapse(text: String): String =
        if (!text.contains("<$TAG ")) text else BLOCK.replace(text) { unescape(it.groupValues[1]) }

    private val ATTACHED_FILES = Regex("<attached-files>[\\s\\S]*?</attached-files>")

    /** Realtime voice CLI's private envelope contains the actual input and a separate
     * transcript delta. Only the former is safe to use as a title seed. */
    fun isRealtimeTitle(title: String): Boolean = title.trimStart().startsWith("<realtime_delegation")

    fun cleanTitle(title: String): String {
        if (isRealtimeTitle(title)) {
            val input = title.substringBefore("<transcript_delta>").substringAfter("<input>", "")
            if (!input.contains("</input>")) return ""
            return unescape(input.substringBefore("</input>")).trim()
        }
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

    private fun escape(value: String) = value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unescape(value: String) = value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}
