package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.style.TextDecoration

data class FormattedInlineResult(
    val annotatedString: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>
)

private val HEX_COLOR_REGEX = Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
private val HEX_0X_COLOR_REGEX = Regex("^(?:Color\\()?0x([0-9a-fA-F]{6,8})\\)?$")
private val HEX_0X_PREFIX_REGEX = Regex("^(?:Color\\()?0x")
private val RGB_COLOR_REGEX = Regex("^rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)(?:\\s*,\\s*([\\d.]+))?\\s*\\)$", RegexOption.IGNORE_CASE)

fun parseHexOrRgbColor(str: String): Color? {
    val clean = str.trim()
    if (clean.matches(HEX_COLOR_REGEX)) {
        return try {
            val hex = clean.removePrefix("#")
            val argb = when (hex.length) {
                3 -> {
                    val r = hex[0]; val g = hex[1]; val b = hex[2]
                    "FF$r$r$g$g$b$b".toLong(16)
                }
                6 -> "FF$hex".toLong(16)
                8 -> hex.toLong(16)
                else -> return null
            }
            Color(argb)
        } catch (_: Exception) { null }
    }
    if (clean.matches(HEX_0X_COLOR_REGEX)) {
        return try {
            val hex = clean.replace(HEX_0X_PREFIX_REGEX, "").removeSuffix(")")
            val argb = if (hex.length == 6) "FF$hex".toLong(16) else hex.toLong(16)
            Color(argb)
        } catch (_: Exception) { null }
    }
    val rgbMatch = RGB_COLOR_REGEX.find(clean)
    if (rgbMatch != null) {
        return try {
            val r = rgbMatch.groupValues[1].toInt().coerceIn(0, 255)
            val g = rgbMatch.groupValues[2].toInt().coerceIn(0, 255)
            val b = rgbMatch.groupValues[3].toInt().coerceIn(0, 255)
            val a = (rgbMatch.groupValues.getOrNull(4)?.toFloatOrNull() ?: 1f).coerceIn(0f, 1f)
            Color(r / 255f, g / 255f, b / 255f, a)
        } catch (_: Exception) { null }
    }
    return null
}

// Recognize visible references without changing the original message or code blocks.
internal val WEB_LINK = Regex("""(?i)(?<![\w@])(?:(?:https?://|www\.)[^\s<>"`\u3000，。；：！？、（）【】《》]+|(?:localhost|127\.0\.0\.1):\d{1,5}(?:[/?#][^\s<>"`\u3000，。；：！？、（）【】《》]*)?)(?![\w])""")
internal val ARTIFACT_PATH = Regex("""(?<![\w:/@.-])(?:/|(?:\.\.?/)*)(?:[\w.%~+@-]+/)*[\w.%~+@-]+\.(?:md|markdown|mdx|pdf|apk|apks|xapk|zip|tar|gz|7z|docx|xlsx|pptx|txt|log|json|jsonl|xml|yaml|yml|toml|ini|cfg|conf|properties|csv|kt|kts|rs|py|js|ts|tsx|html|css|java|sh|png|jpg|jpeg|webp|gif|svg|mp4|mp3|wav|diff|patch)(?::\d+(?::\d+)?|#L\d+(?:-L\d+)?)?(?![\w./-])""", RegexOption.IGNORE_CASE)

// Absolute paths, relative directories and well-known project files.
internal val PROJECT_REFERENCE = Regex("""(?<![\w:/@.-])(?:(?:~?/(?:[\w.%~+@-]+/)+[\w.%~+@-]+/?|/(?:root|tmp|home|opt|usr|etc|workspace|storage|sdcard)/?)(?![\w./-])|(?:/|(?:\.\.?/)*)(?:[\w.%~+@-]+/)+(?![\w./-\u4E00-\u9FFF])|(?:/|(?:\.\.?/)*)(?:[\w.%~+@-]+/)*(?:Dockerfile|Makefile|Jenkinsfile|README|LICENSE|\.gitignore|\.gitattributes|\.editorconfig|\.env|\.npmrc|\.bashrc|\.git|\.cargo|\.github)(?![\w./-]))""", RegexOption.IGNORE_CASE)
internal val FILE_URI_REFERENCE = Regex("""(?i)file:///[^\s<>"`,;，。；：！？、（）【】《》]+""")
internal val GIT_HASH = Regex("""(?i)(?<![\w#])(?=[a-f0-9]{7,40}(?![\w]))(?=[a-f0-9]*[0-9])(?=[a-f0-9]*[a-f])[a-f0-9]{7,40}(?![\w])""")
private val OUTPUT_REFERENCE = Regex(
    "(?:${WEB_LINK.pattern})|(?:${FILE_URI_REFERENCE.pattern})|(?:${ARTIFACT_PATH.pattern})|(?:${PROJECT_REFERENCE.pattern})|(?:${GIT_HASH.pattern})",
    RegexOption.IGNORE_CASE
)

internal fun linkifyOutput(
    text: String,
    handler: FileLinkHandler,
    color: Color
): AnnotatedString = AnnotatedString.Builder(text).apply {
    OUTPUT_REFERENCE.findAll(text).forEach { match ->
        val raw = match.value
        val isWeb = WEB_LINK.matches(raw)
        val target = if (isWeb || FILE_URI_REFERENCE.matches(raw)) trimBareWebLink(raw) else raw
        if (target.isNotEmpty()) {
            val start = match.range.first
            val end = start + target.length
            val style = TextLinkStyles(style = SpanStyle(color = color, textDecoration = TextDecoration.Underline))
            if (isWeb) addLink(LinkAnnotation.Url(webLinkTarget(target), style), start, end)
            else if (GIT_HASH.matches(target)) handler.onOpenCommit?.let { openCommit ->
                addLink(LinkAnnotation.Clickable(target, style, linkInteractionListener = { openCommit(target) }), start, end)
            }
            else addLink(LinkAnnotation.Clickable(target, style, linkInteractionListener = { handler.onOpenFile(target) }), start, end)
        }
    }
}.toAnnotatedString()

/** Linkify literal tool/log output without interpreting its Markdown, changing spaces or touching code. */
@Composable
fun rememberLinkedOutput(text: String): AnnotatedString {
    val handler = LocalFileLinkHandler.current
    val color = chatContentColors().linkMuted
    return remember(text, handler, color) {
        linkifyOutput(text, handler, color)
    }
}

internal fun trimBareWebLink(value: String): String {
    var end = value.length
    while (end > 0) {
        val last = value[end - 1]
        if (last in ".,;:!?" ||
            (last == ')' && value.take(end).count { it == ')' } > value.take(end).count { it == '(' }) ||
            (last == ']' && value.take(end).count { it == ']' } > value.take(end).count { it == '[' })) end--
        else break
    }
    return value.substring(0, end)
}
