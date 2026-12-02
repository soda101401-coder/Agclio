package ai.antigem.ui.components

import ai.antigem.theme.AppColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle

/** Shared lexical roles; independent of Compose and Sora presentation. */
enum class SyntaxRole { TEXT, KEYWORD, CONTROL, TYPE, STRING, NUMBER, COMMENT, FUNCTION, ANNOTATION, TAG, ATTRIBUTE }
data class SyntaxToken(val column: Int, val role: SyntaxRole)
data class SyntaxLine(val state: Int, val tokens: List<SyntaxToken>)

object CodeSyntax {
    private val keywords = ("package import from as use namespace func def class struct interface type val var const let function fn pub mut impl trait enum union typedef template typename public private protected internal override abstract sealed virtual static final volatile transient synchronized native extern inline constexpr explicit friend operator alias fun suspend data companion object open lateinit typealias new extends implements export declare async await lambda nonlocal global pass assert unsafe crate chan select match where SELECT FROM WHERE INSERT UPDATE DELETE JOIN TABLE CREATE ALTER DROP UNION").split(' ').toSet()
    private val control = ("if else elif elseif for foreach while do switch case default break continue return goto yield try catch finally throw throws raise except with defer go range in is not and or loop then fi done esac").split(' ').toSet()
    private val types = ("String Int Long Float Double Boolean Char Byte Short List Map Set Array Any Unit Nothing Throwable Exception Result StateFlow Flow int int8 int16 int32 int64 uint uint8 uint16 uint32 uint64 usize isize float float32 float64 double bool boolean string rune byte char short long void any nil null None True False true false self this super number dict tuple str Promise").split(' ').toSet()
    private val hashLanguages = setOf("python", "bash", "yaml", "php", "toml", "ini", "dockerfile", "ruby", "r", "makefile")
    private val htmlLanguages = setOf("html", "xml", "svg", "vue", "jsx", "tsx", "php")
    private val extensions = setOf("python","bash","kotlin","java","rust","javascript","typescript","jsx","tsx","json","yaml","toml","xml","html","svg","css","go","c","cpp","sql","php","ruby","ini","dockerfile","makefile","swift","lua","r")

    fun normalize(language: String): String = when (val lang = language.trim().lowercase()) {
        "py" -> "python"
        "sh", "shell", "zsh", "shellsession", "terminal" -> "bash"
        "kt", "kts" -> "kotlin"
        "rs" -> "rust"
        "js", "mjs", "cjs" -> "javascript"
        "ts" -> "typescript"
        "yml" -> "yaml"
        "htm", "xhtml" -> "html"
        "h", "hpp", "cc", "cxx" -> "cpp"
        "rb" -> "ruby"
        else -> lang
    }

    fun fileLanguage(path: String): String? {
        val name = path.substringAfterLast('/').substringBefore('#').substringBefore(':')
        val lang = normalize(name.substringAfterLast('.', name))
        return lang.takeIf { it in extensions }
    }

    // State: block comment, HTML comment, triple single/double quote, multiline backtick.
    fun tokenizeLine(line: CharSequence, state: Int, language: String): SyntaxLine {
        val lang = normalize(language)
        val tokens = ArrayList<SyntaxToken>()
        var i = 0
        var current = state
        fun add(role: SyntaxRole) {
            if (tokens.lastOrNull()?.role != role) tokens.add(SyntaxToken(i, role))
        }
        fun starts(value: String) = i + value.length <= line.length &&
            value.indices.all { line[i + it] == value[it] }
        while (i < line.length) {
            if (current != 0) {
                val end = when (current) { 1 -> "*/"; 2 -> "-->"; 3 -> "'''"; 4 -> "\"\"\""; else -> "\u0060" }
                add(if (current <= 2) SyntaxRole.COMMENT else SyntaxRole.STRING)
                val next = line.indexOf(end, i)
                if (next < 0) break
                i = next + end.length
                current = 0
                continue
            }
            val ch = line[i]
            when {
                (starts("//") && lang !in hashLanguages) || (ch == '#' && lang in hashLanguages) ||
                    (starts("--") && lang == "sql") -> { add(SyntaxRole.COMMENT); break }
                starts("/*") && lang !in hashLanguages -> { add(SyntaxRole.COMMENT); i += 2; current = 1 }
                starts("<!--") && lang in htmlLanguages -> { add(SyntaxRole.COMMENT); i += 4; current = 2 }
                (lang == "python" && starts("'''")) || (lang in setOf("python","kotlin","java") && starts("\"\"\"")) -> {
                    add(SyntaxRole.STRING); current = if (ch == '\'') 3 else 4; i += 3
                }
                ch == '"' || ch == '\'' || ch == '\u0060' -> {
                    val start = i
                    val quote = ch
                    i++
                    var closed = false
                    while (i < line.length) {
                        if (line[i] == '\\' && i + 1 < line.length) i += 2
                        else if (line[i++] == quote) { closed = true; break }
                    }
                    val after = i
                    var next = after
                    while (next < line.length && line[next].isWhitespace()) next++
                    i = start
                    add(if (lang == "json" && closed && next < line.length && line[next] == ':') SyntaxRole.ATTRIBUTE else SyntaxRole.STRING)
                    i = after
                    if (!closed && quote == '\u0060' && lang in setOf("javascript","typescript","jsx","tsx")) current = 5
                }
                ch == '<' && lang in htmlLanguages && i + 1 < line.length &&
                    (line[i+1].isLetter() || line[i+1] == '/') -> {
                    add(SyntaxRole.TAG); i++
                    while (i < line.length && line[i] != '>') i++
                    if (i < line.length) i++
                }
                ch.isDigit() -> {
                    add(SyntaxRole.NUMBER); i++
                    while (i < line.length && (line[i].isDigit() || line[i] in ".xXabcdefABCDEF_")) i++
                }
                ch == '@' && i + 1 < line.length && line[i+1].isLetter() -> {
                    add(SyntaxRole.ANNOTATION); i++
                    while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                }
                ch.isLetter() || ch == '_' || ch == '$' -> {
                    val start = i
                    var end = i + 1
                    while (end < line.length && (line[end].isLetterOrDigit() || line[end] == '_' || line[end] == '$')) end++
                    val word = line.subSequence(start,end).toString()
                    var next = end
                    while (next < line.length && line[next].isWhitespace()) next++
                    add(when {
                        word in control -> SyntaxRole.CONTROL
                        word in keywords -> SyntaxRole.KEYWORD
                        word in types -> SyntaxRole.TYPE
                        next < line.length && line[next] == '(' -> SyntaxRole.FUNCTION
                        else -> SyntaxRole.TEXT
                    })
                    i = end
                }
                else -> { add(SyntaxRole.TEXT); i++ }
            }
        }
        return SyntaxLine(current, tokens)
    }
}

data class SyntaxPalette(val colors: List<Color>) {
    fun color(role: SyntaxRole) = colors[role.ordinal]
    companion object {
        fun current() = SyntaxPalette(listOf(
            AppColors.codeText, AppColors.syntaxKeyword, AppColors.syntaxControl,
            AppColors.syntaxType, AppColors.syntaxString, AppColors.syntaxNumber,
            AppColors.syntaxComment, AppColors.syntaxFunction, AppColors.syntaxAnnotation,
            AppColors.syntaxTag, AppColors.syntaxAttribute
        ))
    }
}

fun highlightSourceCode(code: String, language: String, palette: SyntaxPalette = SyntaxPalette.current()): AnnotatedString {
    val builder = AnnotatedString.Builder(code)
    if (code.isNotEmpty()) builder.addStyle(SpanStyle(color = palette.color(SyntaxRole.TEXT)), 0, code.length)
    var state = 0
    var offset = 0
    val lang = CodeSyntax.normalize(language)
    if (lang in setOf("text", "plain", "plaintext", "log")) return builder.toAnnotatedString()
    for (line in code.lineSequence()) {
        val result = CodeSyntax.tokenizeLine(line, state, lang)
        state = result.state
        result.tokens.forEachIndexed { index, token ->
            val end = result.tokens.getOrNull(index + 1)?.column ?: line.length
            if (end > token.column && token.role != SyntaxRole.TEXT) {
                builder.addStyle(SpanStyle(color = palette.color(token.role)), offset + token.column, offset + end)
            }
        }
        offset += line.length
        if (offset < code.length && code[offset] == '\r') offset++
        if (offset < code.length && code[offset] == '\n') offset++
    }
    return builder.toAnnotatedString()
}
