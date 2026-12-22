package ai.antigem.ui.components

import androidx.compose.ui.graphics.toArgb
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.ChatContentColors
import ai.antigem.theme.ChatPaletteSettings
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.ui.unit.em
import ai.antigem.theme.AppColors
import ai.antigem.theme.ThemeManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.*
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.Density
import ru.noties.jlatexmath.JLatexMathDrawable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.regex.Pattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FormattedInlineResult(
    val annotatedString: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>
)

fun parseHexOrRgbColor(str: String): Color? {
    val clean = str.trim()
    if (clean.matches(Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$"))) {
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
    if (clean.matches(Regex("^(?:Color\\()?0x([0-9a-fA-F]{6,8})\\)?$"))) {
        return try {
            val hex = clean.replace(Regex("^(?:Color\\()?0x"), "").removeSuffix(")")
            val argb = if (hex.length == 6) "FF$hex".toLong(16) else hex.toLong(16)
            Color(argb)
        } catch (_: Exception) { null }
    }
    val rgbMatch = Regex("^rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)(?:\\s*,\\s*([\\d.]+))?\\s*\\)$", RegexOption.IGNORE_CASE).find(clean)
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

/**
 * Formats rich inline Markdown text with native JLatexMath inline rendering for symbols & equations,
 * and live Color Swatch previews in code.
 */
private val BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)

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

/** Linkify literal tool/log output without interpreting its Markdown, changing spaces or touching code. */
@Composable
fun rememberLinkedOutput(text: String): AnnotatedString {
    val handler = LocalFileLinkHandler.current
    val color = chatContentColors().linkMuted
    return remember(text, handler, color) {
        AnnotatedString.Builder(text).apply {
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

private val INLINE_MARKDOWN_PATTERN: Pattern = Pattern.compile(
    // a link to a file relative to the chat's project folder ([Foo.kt](src/Foo.kt#L42), as VS Code chats write them):
    // no scheme, and a "/" or "." in it so plain words in parentheses stay text
    "(\\[(.*?)\\]\\(((?:https?|file|conversation)://[^\\s)]+|/[^\\s)]+|(?![A-Za-z][A-Za-z0-9+.\\-]*:)(?=[^\\s)]*[./])[A-Za-z0-9_.~\\-][^\\s)]*)\\))|" +       // 1: Markdown Link [text](url)
    "(<a\\s+href=[\"']((?:https?|file|conversation)://[^\"']+|/[^\"']+)[\"']\\s*>(.*?)</a>)|" + // 4: HTML Link
    "(${FILE_URI_REFERENCE.pattern})|" +
    "(?:<(?i:${WEB_LINK.pattern})>)|" +
    "(?i:${WEB_LINK.pattern})|" +
    "(?i:${ARTIFACT_PATH.pattern})|" +
    "(?i:${PROJECT_REFERENCE.pattern})|" +
    "(?i:${GIT_HASH.pattern})|" +
    "(conversation://[a-zA-Z0-9_./\\-#]+)|" +                                         // 8: Bare conversation link
    "(`([^`\\n]+)`)|" +                                                               // 9: Inline code `code`
    "(<code>(.*?)</code>)|" +                                                         // 11: HTML code <code>code</code>
    "([$]{1,2}([^$\\n]+)[$]{1,2})|" +                                                 // 13: Inline Math $formula$
    "(\\\\\\((.*?)\\\\\\))|" +                                                        // 15: Inline Math \(formula\)
    "(\\*{3}(.+?)\\*{3})|" +                                                          // 17: Bold-Italic ***text***
    "(___([^_\\n]+)___)|" +                                                           // 19: Bold-Italic ___text___
    "(\\*{2}(.+?)\\*{2})|" +                                                          // 21: Bold **text**
    "(__([^_\\n]+)__)|" +                                                             // 23: Bold __text__
    "(<b>(.*?)</b>)|" +                                                               // 25: HTML bold <b>text</b>
    "(<strong>(.*?)</strong>)|" +                                                     // 27: HTML strong <strong>text</strong>
    "(~~(.+?)~~)|" +                                                                  // 29: Strikethrough ~~text~~
    "(<s>(.*?)</s>)|" +                                                               // 31: HTML strike <s>text</s>
    "(<del>(.*?)</del>)|" +                                                           // 33: HTML del <del>text</del>
    "(<strike>(.*?)</strike>)|" +                                                     // 35: HTML strike <strike>text</strike>
    "(<u>(.*?)</u>)|" +                                                               // 37: HTML underline <u>text</u>
    "(\\*(?!\\s)(.+?)(?<!\\s)\\*)|" +                                                 // 39: Italic *text*
    "(_(?!\\s)([^_\\n]+?)(?<!\\s)_)|" +                                               // 41: Italic _text_
    "(<i>(.*?)</i>)|" +                                                               // 43: HTML italic <i>text</i>
    "(<em>(.*?)</em>)|" +                                                             // 45: HTML em <em>text</em>
    "(<kbd>(.*?)</kbd>)",                                                             // 47: HTML kbd <kbd>text</kbd>
    Pattern.DOTALL or Pattern.CASE_INSENSITIVE
)

/** Provided only by the chat message timeline (and its live appearance preview). */
val LocalChatContentMuted = compositionLocalOf { false }

object MarkdownTextCache {
    private data class CacheKey(
        val text: String,
        val strikethrough: Boolean,
        val dark: Boolean,
        val muted: Boolean,
        val palette: ChatContentColors,
        val hasCommitHandler: Boolean,
        val density: Float,
        val fontScale: Float
    )
    private val cache = android.util.LruCache<CacheKey, FormattedInlineResult>(600)

    fun trimMemory(maxEntries: Int = 96) {
        cache.trimToSize(maxEntries)
    }

    private fun makeKey(
        text: String,
        isStrikethrough: Boolean,
        isDark: Boolean,
        density: Density?,
        hasCommitHandler: Boolean,
        muted: Boolean,
        palette: ChatContentColors
    ) = CacheKey(
        text = text,
        strikethrough = isStrikethrough,
        dark = isDark,
        muted = muted,
        palette = palette,
        hasCommitHandler = hasCommitHandler,
        density = density?.density ?: 0f,
        fontScale = density?.fontScale ?: 0f
    )

    fun peek(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        hasCommitHandler: Boolean = false,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark)
    ): FormattedInlineResult? {
        return cache.get(makeKey(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette))
    }

    fun put(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        hasCommitHandler: Boolean = false,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark),
        result: FormattedInlineResult
    ) {
        cache.put(makeKey(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette), result)
    }

    fun getOrCompute(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        fileLinkHandler: FileLinkHandler? = null,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark)
    ): FormattedInlineResult {
        val hasCommitHandler = fileLinkHandler?.onOpenCommit != null
        val cacheKey = makeKey(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette)
        cache.get(cacheKey)?.let { return it }

        // Fast path for plain text without markdown tokens, link/path references, or semantic emoji:
        // emoji substitution lives in the rich builder, so skipping it here would leave
        // status emoji as raw glyphs in plain sentences.
        if (!text.contains('*') && !text.contains('_') && !text.contains('`') &&
            !text.contains('[') && !text.contains('<') && !text.contains('$') &&
            !text.contains('\\') && !text.contains('~') &&
            !text.contains("file://", true) && !text.contains("conversation://", true) &&
            !ARTIFACT_PATH.containsMatchIn(text) && !WEB_LINK.containsMatchIn(text) &&
            !PROJECT_REFERENCE.containsMatchIn(text) && !GIT_HASH.containsMatchIn(text) &&
            !SEMANTIC_EMOJI_REGEX.containsMatchIn(text)
        ) {
            val clean = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text
            val str = if (isStrikethrough) {
                AnnotatedString(clean, spanStyles = listOf(AnnotatedString.Range(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)), 0, clean.length)))
            } else {
                AnnotatedString(clean)
            }
            return FormattedInlineResult(str, emptyMap())
        }

        // Cached results never capture a conversation-scoped FileLinkHandler closure:
        // reference pills read LocalFileLinkHandler.current at composition time and
        // conversation:// links resolve ActiveFileLinkHandlerHolder.current at click time.
        val res = buildRichAnnotatedString(
            text = text,
            globalStrikethrough = isStrikethrough,
            isDark = isDark,
            density = density,
            fileLinkHandler = null,
            hasCommitHandler = hasCommitHandler,
            muted = muted,
            palette = palette
        )
        cache.put(cacheKey, res)
        return res
    }
}

@Composable
fun FormattedInlineText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = TextStyle(
        fontSize = LocalChatVisualStyle.current.tokens()?.bodySize ?: 15.5.sp,
        lineHeight = LocalChatVisualStyle.current.tokens()?.lineHeight ?: 25.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None
        ),
        color = if (LocalChatContentMuted.current) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onSurface
        }
    ),
    isStrikethrough: Boolean = false
) {
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val hasCommitHandler = fileLinkHandler.onOpenCommit != null

    val muted = LocalChatContentMuted.current
    val palette = chatContentColors()
    val syncHit = remember(text, isStrikethrough, isDark, palette, density, hasCommitHandler, muted) {
        MarkdownTextCache.peek(
            text = text,
            isStrikethrough = isStrikethrough,
            isDark = isDark,
            density = density,
            hasCommitHandler = hasCommitHandler,
            muted = muted,
            palette = palette
        )
    }
    val latestText by rememberUpdatedState(text)
    val asyncResult by produceState(
        syncHit ?: remember {
            val initial = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text
            val str = if (isStrikethrough) {
                AnnotatedString(
                    initial,
                    spanStyles = listOf(
                        AnnotatedString.Range(
                            SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)),
                            0,
                            initial.length
                        )
                    )
                )
            } else {
                AnnotatedString(initial)
            }
            FormattedInlineResult(str, emptyMap())
        },
        isStrikethrough,
        isDark,
        palette,
        density,
        hasCommitHandler,
        muted
    ) {
        var cacheJob: Job? = null
        snapshotFlow { latestText }
            .conflate()
            .collect { targetText ->
                cacheJob?.cancel()
                val hit = MarkdownTextCache.peek(
                    text = targetText,
                    isStrikethrough = isStrikethrough,
                    isDark = isDark,
                    density = density,
                    hasCommitHandler = hasCommitHandler,
                    muted = muted,
                    palette = palette
                )
                if (hit != null) {
                    value = hit
                } else {
                    val computed = withContext(Dispatchers.Default) {
                        buildRichAnnotatedString(
                            text = targetText,
                            globalStrikethrough = isStrikethrough,
                            isDark = isDark,
                            density = density,
                            fileLinkHandler = null,
                            hasCommitHandler = hasCommitHandler,
                            muted = muted,
                            palette = palette
                        )
                    }
                    value = computed
                    // Persist only after streaming stabilizes to avoid thrashing the LRU cache.
                    cacheJob = launch {
                        delay(250L)
                        MarkdownTextCache.put(
                            text = targetText,
                            isStrikethrough = isStrikethrough,
                            isDark = isDark,
                            density = density,
                            hasCommitHandler = hasCommitHandler,
                            muted = muted,
                            palette = palette,
                            result = computed
                        )
                    }
                }
            }
    }
    val result = syncHit ?: asyncResult

    Text(
        text = result.annotatedString,
        inlineContent = result.inlineContent,
        style = style,
        modifier = modifier
    )
}


private fun strikethroughColor(isDark: Boolean): Color =
    if (isDark) Color(0xFFA1A1AA) else Color(0xFF52525B)

private fun appendFormattedContent(
    builder: AnnotatedString.Builder,
    content: String,
    isDark: Boolean,
    density: Density?,
    fileLinkHandler: FileLinkHandler?,
    hasCommitHandler: Boolean,
    inlineContentMap: MutableMap<String, InlineTextContent>,
    depth: Int,
    muted: Boolean,
    palette: ChatContentColors
) {
    if (depth >= 3 || (!content.contains('[') && !content.contains('<') && !content.contains('`') &&
        !content.contains('$') && !content.contains('*') && !content.contains('_') &&
        !content.contains("conversation://", ignoreCase = true) && !content.contains("file://", ignoreCase = true) &&
        !WEB_LINK.containsMatchIn(content) && !ARTIFACT_PATH.containsMatchIn(content) &&
        !PROJECT_REFERENCE.containsMatchIn(content) && !GIT_HASH.containsMatchIn(content) &&
        !SEMANTIC_EMOJI_REGEX.containsMatchIn(content))) {
        builder.append(content)
        return
    }

    val nested = buildRichAnnotatedString(
        text = content,
        globalStrikethrough = false,
        isDark = isDark,
        density = density,
        fileLinkHandler = fileLinkHandler,
        hasCommitHandler = hasCommitHandler,
        depth = depth + 1,
        muted = muted,
        palette = palette
    )
    builder.append(nested.annotatedString)
    inlineContentMap.putAll(nested.inlineContent)
}

internal fun buildRichAnnotatedString(
    text: String,
    globalStrikethrough: Boolean = false,
    isDark: Boolean = false,
    density: Density? = null,
    fileLinkHandler: FileLinkHandler? = null,
    hasCommitHandler: Boolean = fileLinkHandler?.onOpenCommit != null,
    depth: Int = 0,
    muted: Boolean = false,
    palette: ChatContentColors = ChatPaletteSettings.colors(isDark)
): FormattedInlineResult {
    val builder = AnnotatedString.Builder()
    val inlineContentMap = mutableMapOf<String, InlineTextContent>()

    if (globalStrikethrough) {
        builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)))
    }

    // Pre-process <br> tags and unwrap redundant outer brackets around inline reference pills
    val normalizedText = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text
    val cleanText = if (depth == 0) unwrapParenthesizedReferencePills(normalizedText) else normalizedText

    val matcher = INLINE_MARKDOWN_PATTERN.matcher(cleanText)
    var directoryHint: String? = null
    fun hintFor(path: String): String? {
        if (path.startsWith("/")) {
            directoryHint = path.takeIf { isDirectoryReference(it) }
            return null
        }
        return directoryHint?.takeIf { '/' !in path && path != "." && path != ".." }
    }
    var lastEnd = 0

    while (matcher.find()) {
        val start = matcher.start()
        val end = matcher.end()

        if (start > lastEnd) {
            val gap = cleanText.substring(lastEnd, start)
            if ('\n' in gap) directoryHint = null
            appendPlainTextWithSemanticIcons(builder, gap, inlineContentMap, muted)
        }

        val fullMatch = matcher.group()

        if (fullMatch.startsWith("[") && fullMatch.contains("](")) {
            // Markdown Link [title](url)
            val linkTitle = fullMatch.substringAfter("[").substringBefore("](")
            val linkUrl = fullMatch.substringAfter("](").substringBeforeLast(")")
            val isConversation = linkUrl.startsWith("conversation://", ignoreCase = true)
            // a relative path (no scheme) is a file in the chat's project folder; the link handler resolves it
            val isRelativeFile = !linkUrl.contains("://") && !linkUrl.startsWith("/")
            val isFile = linkUrl.startsWith("file://", ignoreCase = true) || linkUrl.startsWith("/") || isRelativeFile

            if (isConversation) {
                val convId = linkUrl.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                val displayLabel = if (linkTitle.isNotBlank() && !linkTitle.startsWith("conversation://", ignoreCase = true)) {
                    linkTitle
                } else {
                    "Chat #${convId.take(8)}"
                }

                appendConversationPill(
                    builder = builder,
                    displayLabel = displayLabel,
                    convId = convId,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else if (isFile) {
                val cleanPath = linkUrl.removePrefix("file://").substringBefore("#")
                val fileName = java.io.File(cleanPath).name.ifBlank { cleanPath }
                val displayLabel = if (linkTitle.isBlank() || linkTitle.startsWith("file://", ignoreCase = true) || linkTitle.startsWith("/")) {
                    fileName
                } else {
                    linkTitle
                }

                appendReferencePill(
                    builder = builder,
                    displayLabel = displayLabel,
                    targetPath = linkUrl,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else {
                appendWebPill(
                    builder = builder,
                    displayLabel = linkTitle.ifBlank { linkUrl },
                    targetUrl = linkUrl,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            }
        } else if (fullMatch.startsWith("<a", ignoreCase = true)) {
            // HTML Link <a href="url">title</a>
            val linkUrl = matcher.group(5) ?: ""
            val linkTitle = matcher.group(6) ?: ""
            val isConversation = linkUrl.startsWith("conversation://", ignoreCase = true)
            val isFile = linkUrl.startsWith("file://", ignoreCase = true) || linkUrl.startsWith("/")

            if (isConversation) {
                val convId = linkUrl.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                val displayLabel = if (linkTitle.isNotBlank() && !linkTitle.startsWith("conversation://", ignoreCase = true)) {
                    linkTitle
                } else {
                    "Chat #${convId.take(8)}"
                }

                appendConversationPill(
                    builder = builder,
                    displayLabel = displayLabel,
                    convId = convId,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else if (isFile) {
                val cleanPath = linkUrl.removePrefix("file://").substringBefore("#")
                val fileName = java.io.File(cleanPath).name.ifBlank { cleanPath }
                val displayLabel = if (linkTitle.isBlank() || linkTitle.startsWith("file://", ignoreCase = true) || linkTitle.startsWith("/")) fileName else linkTitle
                appendReferencePill(
                    builder = builder,
                    displayLabel = displayLabel,
                    targetPath = linkUrl,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else {
                appendWebPill(
                    builder = builder,
                    displayLabel = linkTitle.ifBlank { linkUrl },
                    targetUrl = linkUrl,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            }
        } else if (fullMatch.startsWith("<") && fullMatch.endsWith(">") && WEB_LINK.matches(fullMatch.substring(1, fullMatch.length - 1))) {
            val target = fullMatch.substring(1, fullMatch.length - 1)
            appendWebPill(builder, target, target, isDark, muted, density, fileLinkHandler, inlineContentMap)
        } else if (WEB_LINK.matches(fullMatch)) {
            val target = trimBareWebLink(fullMatch)
            appendWebPill(builder, target, target, isDark, muted, density, fileLinkHandler, inlineContentMap)
            builder.append(fullMatch.substring(target.length))
        } else if (fullMatch.startsWith("conversation://", ignoreCase = true)) {
            // Bare conversation link
            val convId = fullMatch.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
            val displayLabel = "Chat #${convId.take(8)}"
            appendConversationPill(builder, displayLabel, convId, isDark, muted, density, fileLinkHandler, inlineContentMap)
        } else if (GIT_HASH.matches(fullMatch)) {
            if (!hasCommitHandler) {
                val neutralChipBg = if (isDark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.06f)
                builder.pushStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.88.em, background = neutralChipBg))
                builder.append("\u2009$fullMatch\u2009")
                builder.pop()
            } else {
                appendReferencePill(builder, fullMatch, fullMatch, isDark, muted, openCommit = fileLinkHandler?.onOpenCommit,
                    isCommit = true, density = density, fileLinkHandler = fileLinkHandler, inlineContentMap = inlineContentMap)
            }
        } else if (FILE_URI_REFERENCE.matches(fullMatch) || ARTIFACT_PATH.matches(fullMatch) || PROJECT_REFERENCE.matches(fullMatch)) {
            // Bare file link
            val reference = if (FILE_URI_REFERENCE.matches(fullMatch)) trimBareWebLink(fullMatch) else fullMatch
            appendReferencePill(
                builder = builder,
                displayLabel = reference,
                targetPath = reference,
                directoryHint = hintFor(reference),
                isDark = isDark,
                muted = muted,
                density = density,
                fileLinkHandler = fileLinkHandler,
                inlineContentMap = inlineContentMap
            )
            builder.append(fullMatch.substring(reference.length))
        } else if ((fullMatch.startsWith("`") && fullMatch.endsWith("`")) || fullMatch.startsWith("<code", ignoreCase = true)) {
            // Inline code `...` or <code>...</code> with Color Swatch preview support
            val codeContent = if (fullMatch.startsWith("`")) fullMatch.removeSurrounding("`") else fullMatch.replace(Regex("<[^>]+>"), "")
            val parsedColor = parseHexOrRgbColor(codeContent)
            val fileCandidate = codeContent.trim()
            val isFileReference = (fileCandidate.startsWith("/") && !fileCandidate.startsWith("//") &&
                fileCandidate.indexOf('/', 1) > 1 && !fileCandidate.contains('\n')) || ARTIFACT_PATH.matches(fileCandidate) || PROJECT_REFERENCE.matches(fileCandidate) ||
                FILE_URI_REFERENCE.matches(fileCandidate)
            if (WEB_LINK.matches(fileCandidate)) {
                appendWebPill(builder, fileCandidate, fileCandidate, isDark, muted, density, fileLinkHandler, inlineContentMap)
            } else if (GIT_HASH.matches(fileCandidate) && hasCommitHandler) {
                appendReferencePill(builder, fileCandidate, fileCandidate, isDark, muted,
                    openCommit = fileLinkHandler?.onOpenCommit, isCommit = true, density = density, fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap)
            } else if (isFileReference) {
                appendReferencePill(
                    builder = builder,
                    displayLabel = fileCandidate,
                    targetPath = fileCandidate,
                    directoryHint = hintFor(fileCandidate),
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else if (parsedColor != null) {
                val swatchId = "color_swatch_${inlineContentMap.size}"
                builder.appendInlineContent(swatchId, alternateText = "● ")
                inlineContentMap[swatchId] = InlineTextContent(
                    placeholder = Placeholder(
                        width = 14.sp,
                        height = 14.sp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(parsedColor)
                            .border(1.dp, if (isDark) Color.White.copy(alpha = 0.5f) else Color.Black.copy(alpha = 0.25f), androidx.compose.foundation.shape.CircleShape)
                    )
                }
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = AppColors.onBackground,
                        fontSize = 0.92.em
                    )
                )
                builder.append(codeContent)
                builder.pop()
            } else {
                val neutralChipBg = if (isDark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.06f)
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = neutralChipBg,
                        fontSize = 0.88.em
                    )
                )
                builder.append("\u2009$codeContent\u2009")
                builder.pop()
            }
        } else if ((fullMatch.startsWith("$") && fullMatch.endsWith("$") && fullMatch.length > 2) || (fullMatch.startsWith("\\(") && fullMatch.endsWith("\\)"))) {
            // Native JLatexMath Inline Math
            val mathContent = if (fullMatch.startsWith("$")) fullMatch.removePrefix("$").removeSuffix("$").removePrefix("$").removeSuffix("$").trim()
            else fullMatch.removePrefix("\\(").removeSuffix("\\)").trim()

            val mathId = "inline_math_${inlineContentMap.size}"
            val textSizePx = if (density != null) with(density) { 14.5.sp.toPx() } else 38f
            val baseColor = ThemeManager.colorsOf(ThemeManager.themeFor(isDark)).onBackground.toArgb()

            // \ce{...} / \pu{...} chemistry rewritten into plain LaTeX (Settings → STEM & diagrams), kept one colour
            val texMath = if (ai.antigem.data.render.RenderBundle.isActive(ai.antigem.data.render.RenderComponent.CHEM))
                ai.antigem.data.render.ChemNotation.expand(mathContent) else mathContent
            val drawable = try {
                JLatexMathDrawable.builder(texMath)
                    .textSize(textSizePx)
                    .color(baseColor)
                    .background(android.graphics.Color.TRANSPARENT)
                    .build()
            } catch (_: Exception) { null }

            if (drawable != null && density != null && drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
                val widthSp = with(density) { drawable.intrinsicWidth.toSp() }
                val heightSp = with(density) { drawable.intrinsicHeight.toSp() }

                builder.appendInlineContent(mathId, alternateText = mathContent)
                inlineContentMap[mathId] = InlineTextContent(
                    placeholder = Placeholder(
                        width = widthSp,
                        height = heightSp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                    )
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawIntoCanvas { canvas ->
                            drawable.setBounds(0, 0, size.width.toInt(), size.height.toInt())
                            drawable.draw(canvas.nativeCanvas)
                        }
                    }
                }
            } else {
                val formatted = formatLatexToNativeMath(mathContent)
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Serif,
                        fontStyle = FontStyle.Italic,
                        color = AppColors.onBackground,
                        fontWeight = FontWeight.Medium
                    )
                )
                builder.append(formatted)
                builder.pop()
            }
        } else if (fullMatch.startsWith("***") && fullMatch.endsWith("***") && fullMatch.length >= 6) {
            // Bold Italic ***...***
            val content = fullMatch.removeSurrounding("***")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("___") && fullMatch.endsWith("___") && fullMatch.length >= 6) {
            // Bold Italic ___...___
            val content = fullMatch.removeSurrounding("___")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("**") && fullMatch.endsWith("**") && fullMatch.length >= 4) {
            // Bold **...**
            val content = fullMatch.removeSurrounding("**")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("__") && fullMatch.endsWith("__") && fullMatch.length >= 4) {
            // Bold __...__
            val content = fullMatch.removeSurrounding("__")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<b", ignoreCase = true) || fullMatch.startsWith("<strong", ignoreCase = true)) {
            // HTML Bold <b>...</b> or <strong>...</strong>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("~~") && fullMatch.endsWith("~~") && fullMatch.length >= 4) {
            // Strikethrough ~~...~~
            val content = fullMatch.removeSurrounding("~~")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<u", ignoreCase = true)) {
            // HTML Underline <u>...</u>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.Underline))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("*") && fullMatch.endsWith("*") && fullMatch.length >= 2) {
            // Italic *...*
            val content = fullMatch.removeSurrounding("*")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("_") && fullMatch.endsWith("_") && fullMatch.length >= 2) {
            // Italic _..._
            val content = fullMatch.removeSurrounding("_")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<i", ignoreCase = true) || fullMatch.startsWith("<em", ignoreCase = true)) {
            // HTML Italic <i>...</i> or <em>...</em>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<s", ignoreCase = true) || fullMatch.startsWith("<del", ignoreCase = true) || fullMatch.startsWith("<strike", ignoreCase = true)) {
            // HTML Strikethrough <s>, <del>, <strike>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<kbd", ignoreCase = true)) {
            // HTML Keyboard Key <kbd>key</kbd>
            val content = fullMatch.replace(Regex("<[^>]+>"), "").trim()
            builder.pushStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    background = ai.antigem.theme.AppColors.fill,
                    color = ai.antigem.theme.AppColors.onBackground
                )
            )
            builder.append(" $content ")
            builder.pop()
        } else {
            builder.append(fullMatch)
        }

        lastEnd = end
    }

    if (lastEnd < cleanText.length) {
        appendPlainTextWithSemanticIcons(builder, cleanText.substring(lastEnd), inlineContentMap, muted)
    }

    if (globalStrikethrough) {
        builder.pop()
    }

    return FormattedInlineResult(builder.toAnnotatedString(), inlineContentMap)
}
