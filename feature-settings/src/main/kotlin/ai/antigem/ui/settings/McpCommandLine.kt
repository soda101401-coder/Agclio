package ai.antigem.ui.settings

// Editor syntax groups arguments with quotes; it does not run a shell or interpret backslashes.
internal fun formatMcpCommand(args: List<String>): String = args.joinToString(" ") { arg ->
    if (arg.isEmpty() || arg.any { it.isWhitespace() || it == '\'' || it == '"' }) {
        "'" + arg.replace("'", "'\"'\"'") + "'"
    } else arg
}

internal fun splitMcpCommand(text: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    var started = false
    for (c in text.trim()) {
        when {
            quote != null && c == quote -> quote = null
            quote == null && (c == '"' || c == '\'') -> { quote = c; started = true }
            quote == null && c.isWhitespace() -> if (started) { out.add(cur.toString()); cur.setLength(0); started = false }
            else -> { cur.append(c); started = true }
        }
    }
    if (started) out.add(cur.toString())
    return out
}
