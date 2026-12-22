package ai.antigem.ui.components

/**
 * Strips redundant outer parentheses (`（...）` / `(...)`) when they wrap only inline reference
 * pills (files, commits, conversations, or links), preventing awkward `（ [pill] ）` clutter
 * and orphaned brackets across line wraps while leaving ordinary prose and code untouched.
 */
internal fun unwrapParenthesizedReferencePills(text: String): String {
    if ('(' !in text && '（' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    val n = text.length
    var inBacktick = false

    while (i < n) {
        val ch = text[i]
        if (ch == '`') {
            inBacktick = !inBacktick
            out.append(ch)
            i++
            continue
        }
        if (inBacktick) {
            out.append(ch)
            i++
            continue
        }

        val isFullOpen = ch == '（'
        val isHalfOpen = ch == '('
        if (isFullOpen || isHalfOpen) {
            // Never touch Markdown link targets `](url)` or ASCII function calls like `foo(Main.kt)`.
            val prev = if (i > 0) text[i - 1] else '\u0000'
            val isAsciiIdent = prev in 'a'..'z' || prev in 'A'..'Z' || prev in '0'..'9' || prev == '_'
            val skipHalf = isHalfOpen && prev == ']'
            if (!skipHalf) {
                val closeIdx = findMatchingRefBracket(text, i, if (isFullOpen) '）' else ')')
                if (closeIdx > i + 1) {
                    val inner = text.substring(i + 1, closeIdx)
                    val looksLikeFunctionCall = isHalfOpen && isAsciiIdent && !inner.trimStart().startsWith('[')
                    val pills = if (looksLikeFunctionCall) null else parsePureReferencePillList(inner)
                    if (pills != null) {
                        val lastOut = out.lastOrNull()
                        if (lastOut != null && !lastOut.isWhitespace() && lastOut !in "([（【《\"'“‘：:、,，") {
                            out.append(' ')
                        }
                        out.append(pills.joinToString(" "))
                        val next = text.getOrNull(closeIdx + 1)
                        if (next != null && !next.isWhitespace() && next !in ".,;:!?)]}。，；：！？、）】》\"'”’") {
                            out.append(' ')
                        }
                        i = closeIdx + 1
                        continue
                    }
                }
            }
        }
        out.append(ch)
        i++
    }
    return out.toString()
}

private fun findMatchingRefBracket(text: String, openIdx: Int, closeChar: Char): Int {
    val openChar = text[openIdx]
    var depth = 0
    var nestedHalf = 0
    var inTick = false
    for (j in openIdx until text.length) {
        val c = text[j]
        if (c == '\n') return -1
        if (c == '`') {
            inTick = !inTick
            continue
        }
        if (inTick) continue
        if (openChar == '（') {
            when (c) {
                '（' -> depth++
                '）' -> {
                    depth--
                    if (depth == 0) return j
                }
            }
        } else {
            when (c) {
                '(' -> nestedHalf++
                ')' -> {
                    nestedHalf--
                    if (nestedHalf == 0) return j
                }
            }
        }
    }
    return -1
}

private val SINGLE_REF_ITEM_REGEX = Regex(
    """^(?:""" +
        """\[[^\]\n]+\]\((?:(?:https?|file|conversation)://[^\s)]+|/[^\s)]+|(?![A-Za-z][A-Za-z0-9+.\-]*:)(?=[^\s)]*[./])[A-Za-z0-9_.~\-][^\s)]*)\)""" +
        """|<a\s+href=["'](?:(?:https?|file|conversation)://[^"']+|/[^"']+)["']\s*>[^<\n]+</a>""" +
        """|file:///[^\s<>"`,;，。；：！？、（）【】《》]+""" +
        """|(?:https?://|www\.)[^\s<>"`\u3000，。；：！？、（）【】《》]+""" +
        """|`(?:(?=[a-f0-9]{7,40}`)(?=[a-f0-9]*[0-9])(?=[a-f0-9]*[a-f])[a-f0-9]{7,40}|(?:/|(?:\.\.?/)*)?(?:[\w.%~+@-]+/)*[\w.%~+@-]+\.(?:md|markdown|mdx|pdf|apk|zip|tar|gz|txt|log|json|yaml|yml|toml|kt|kts|rs|py|js|ts|tsx|html|css|java|sh|png|jpg|svg|diff|patch)(?::\d+(?::\d+)?|#L\d+(?:-L\d+)?)?)`""" +
        """|(?:/|(?:\.\.?/)*)?(?:[\w.%~+@-]+/)*[\w.%~+@-]+\.(?:md|markdown|mdx|pdf|apk|zip|tar|gz|txt|log|json|yaml|yml|toml|kt|kts|rs|py|js|ts|tsx|html|css|java|sh|png|jpg|svg|diff|patch)(?::\d+(?::\d+)?|#L\d+(?:-L\d+)?)?""" +
        """|(?=[a-f0-9]{7,40}(?![\w]))(?=[a-f0-9]*[0-9])(?=[a-f0-9]*[a-f])[a-f0-9]{7,40}""" +
        """)""",
    RegexOption.IGNORE_CASE
)

private val REF_SEPARATOR_REGEX = Regex("""^(?:\s*(?:[、,，/·&]|and)\s*|\s+)""", RegexOption.IGNORE_CASE)

private fun parsePureReferencePillList(raw: String): List<String>? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    val items = mutableListOf<String>()
    var pos = 0
    while (pos < s.length) {
        val m = SINGLE_REF_ITEM_REGEX.find(s.substring(pos)) ?: return null
        items += m.value
        pos += m.value.length
        if (pos < s.length) {
            val sep = REF_SEPARATOR_REGEX.find(s.substring(pos)) ?: return null
            if (sep.value.isEmpty()) return null
            pos += sep.value.length
        }
    }
    return items.takeIf { it.isNotEmpty() }
}
