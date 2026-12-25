package ai.antigem.data.session

/** UI validation only. Rust remains authoritative for admission, tests and receipts. */
object ComparisonInput {
    fun argv(text: String): List<String>? {
        if (text.any(Char::isISOControl)) return null
        val parts = mutableListOf<String>()
        val value = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var started = false
        fun flush() { if (started) parts += value.toString(); value.clear(); started = false }
        for (ch in text) {
            when {
                escaped -> { value.append(ch); started = true; escaped = false }
                ch == '\\' && quote != '\'' -> { escaped = true; started = true }
                quote != null -> if (ch == quote) quote = null else value.append(ch)
                ch == '\'' || ch == '"' -> { quote = ch; started = true }
                ch.isWhitespace() -> flush()
                else -> { value.append(ch); started = true }
            }
        }
        if (quote != null || escaped) return null
        flush()
        return parts.takeIf { it.isNotEmpty() && it.first().isNotBlank() &&
            it.size <= 64 && it.all { arg -> arg.toByteArray().size <= 2048 } &&
            it.sumOf { arg -> arg.toByteArray().size } <= 8192 }
    }

    fun mayDispatch(dispatch: String, bound: Boolean, bothBound: Boolean, otherSafe: Boolean, parallel: Boolean): Boolean =
        dispatch == "notSent" && bound && bothBound && (otherSafe || parallel)
}
