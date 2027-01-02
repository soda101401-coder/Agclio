package com.agclio.ui.components

import androidx.compose.ui.graphics.toArgb
import com.agclio.theme.chatContentColors
import com.agclio.theme.ChatContentColors
import com.agclio.theme.ChatPaletteSettings
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.ui.unit.em
import com.agclio.theme.AppColors
import com.agclio.theme.ThemeManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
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

/**
 * Formats rich inline Markdown text with native JLatexMath inline rendering for symbols & equations,
 * and live Color Swatch previews in code.
 */
private val BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val HTML_TAG_REGEX = Regex("<[^>]+>")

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

/**
 * Controls whether inline Markdown renders clickable file/commit/web/conversation pills.
 * DOT chat bubbles set this to `false` so messages use pure IM typography: non-clickable
 * rounded neutral emphasis for inline code/paths and dotted-underline text for web links.
 */
val LocalMarkdownInlinePillsEnabled = compositionLocalOf { true }

private const val INLINE_EMPHASIS_TAG = "agclio_inline_emphasis"
private const val DOTTED_LINK_TAG = "agclio_dotted_link"

object MarkdownTextCache {
    private data class CacheKey(
        val text: String,
        val strikethrough: Boolean,
        val dark: Boolean,
        val muted: Boolean,
        val palette: ChatContentColors,
        val hasCommitHandler: Boolean,
        val inlinePillsEnabled: Boolean,
        val density: Float,
        val fontScale: Float
    )
    private val cache = android.util.LruCache<CacheKey, FormattedInlineResult>(1200)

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
        palette: ChatContentColors,
        inlinePillsEnabled: Boolean = true
    ) = CacheKey(
        text = text,
        strikethrough = isStrikethrough,
        dark = isDark,
        muted = muted,
        palette = palette,
        hasCommitHandler = hasCommitHandler,
        inlinePillsEnabled = inlinePillsEnabled,
        density = density?.density ?: 0f,
        fontScale = density?.fontScale ?: 0f
    )

    internal fun plainFastPath(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false
    ): FormattedInlineResult? {
        // Fast path for plain text without markdown tokens, link/path references, or semantic emoji:
        // emoji substitution lives in the rich builder, so skipping it here would leave
        // status emoji as raw glyphs in plain sentences.
        var hasSlash = false
        var hasDot = false
        var hasColon = false
        var hasHexRun = false
        var hexRun = 0
        var hasEmojiCandidate = false
        for (i in 0 until text.length) {
            val ch = text[i]
            when (ch) {
                '*', '_', '`', '[', '<', '$', '\\', '~' -> return null
                '/' -> { hasSlash = true; hexRun = 0 }
                '.' -> { hasDot = true; hexRun = 0 }
                ':' -> { hasColon = true; hexRun = 0 }
                in '0'..'9', in 'a'..'f', in 'A'..'F' -> {
                    hexRun++
                    if (hexRun >= 7) hasHexRun = true
                }
                else -> {
                    hexRun = 0
                    val code = ch.code
                    if (code in 0x2190..0x2BFF || code == 0xFE0F || Character.isHighSurrogate(ch)) {
                        hasEmojiCandidate = true
                    }
                }
            }
        }
        if ((!hasColon || (!text.contains("file://", true) && !text.contains("conversation://", true))) &&
            (!hasSlash || !ARTIFACT_PATH.containsMatchIn(text)) &&
            (!(hasDot || hasColon) || !WEB_LINK.containsMatchIn(text)) &&
            (!(hasDot || hasSlash || hasColon) || !PROJECT_REFERENCE.containsMatchIn(text)) &&
            (!hasHexRun || !GIT_HASH.containsMatchIn(text)) &&
            (!hasEmojiCandidate || !SEMANTIC_EMOJI_REGEX.containsMatchIn(text))
        ) {
            val clean = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text
            val str = if (isStrikethrough) {
                AnnotatedString(clean, spanStyles = listOf(AnnotatedString.Range(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)), 0, clean.length)))
            } else {
                AnnotatedString(clean)
            }
            return FormattedInlineResult(str, emptyMap())
        }
        return null
    }

    fun peekOrPlain(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        hasCommitHandler: Boolean = false,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark),
        inlinePillsEnabled: Boolean = true
    ): FormattedInlineResult? {
        return peek(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette, inlinePillsEnabled)
            ?: plainFastPath(text, isStrikethrough, isDark)
    }

    fun peek(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        hasCommitHandler: Boolean = false,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark),
        inlinePillsEnabled: Boolean = true
    ): FormattedInlineResult? {
        return cache.get(makeKey(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette, inlinePillsEnabled))
    }

    fun put(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        hasCommitHandler: Boolean = false,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark),
        inlinePillsEnabled: Boolean = true,
        result: FormattedInlineResult
    ) {
        cache.put(makeKey(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette, inlinePillsEnabled), result)
    }

    fun getOrCompute(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        fileLinkHandler: FileLinkHandler? = null,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark),
        inlinePillsEnabled: Boolean = true
    ): FormattedInlineResult {
        val hasCommitHandler = fileLinkHandler?.onOpenCommit != null
        val cacheKey = makeKey(text, isStrikethrough, isDark, density, hasCommitHandler, muted, palette, inlinePillsEnabled)
        cache.get(cacheKey)?.let { return it }

        plainFastPath(text, isStrikethrough, isDark)?.let { return it }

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
            palette = palette,
            inlinePillsEnabled = inlinePillsEnabled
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
    val inlinePillsEnabled = LocalMarkdownInlinePillsEnabled.current
    val palette = chatContentColors()
    val syncHit = remember(text, isStrikethrough, isDark, palette, density, hasCommitHandler, muted, inlinePillsEnabled) {
        MarkdownTextCache.peekOrPlain(
            text = text,
            isStrikethrough = isStrikethrough,
            isDark = isDark,
            density = density,
            hasCommitHandler = hasCommitHandler,
            muted = muted,
            palette = palette,
            inlinePillsEnabled = inlinePillsEnabled
        )
    }
    val result = syncHit ?: rememberAsyncFormattedInlineText(
        text = text,
        isStrikethrough = isStrikethrough,
        isDark = isDark,
        palette = palette,
        density = density,
        hasCommitHandler = hasCommitHandler,
        muted = muted,
        inlinePillsEnabled = inlinePillsEnabled
    )
    val annotated = result.annotatedString
    val emphasisRanges = remember(annotated) {
        if (annotated.isEmpty()) emptyList()
        else annotated.getStringAnnotations(INLINE_EMPHASIS_TAG, 0, annotated.length)
    }
    val linkRanges = remember(annotated) {
        if (annotated.isEmpty()) emptyList()
        else annotated.getStringAnnotations(DOTTED_LINK_TAG, 0, annotated.length)
    }
    val hasDecorations = emphasisRanges.isNotEmpty() || linkRanges.isNotEmpty()
    var textLayoutResult by remember(hasDecorations) { mutableStateOf<InlineDecorationLayout?>(null) }
    val emphasisColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.13f else 0.08f)
    val dottedLinkColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.52f else 0.45f)
    val dashEffect = remember(density, linkRanges.isNotEmpty()) {
        if (linkRanges.isEmpty()) null
        else with(density) { PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.5.dp.toPx()), 0f) }
    }
    val textModifier = if (!hasDecorations) modifier else modifier.drawBehind {
        val measured = textLayoutResult ?: return@drawBehind
        val layout = measured.layout
        val textLen = annotated.length
        if (!inlineDecorationLayoutMatches(annotated, measured.source, layout.layoutInput.text)) return@drawBehind

        if (emphasisRanges.isNotEmpty()) {
            val padX = 2.dp.toPx()
            val insetY = 1.dp.toPx()
            val radius = CornerRadius(7.dp.toPx(), 7.dp.toPx())
            for (range in emphasisRanges) {
                val start = range.start.coerceIn(0, textLen - 1)
                val endExclusive = range.end.coerceIn(start + 1, textLen)
                val startLine = layout.getLineForOffset(start)
                val endLine = layout.getLineForOffset(endExclusive - 1)
                for (line in startLine..endLine) {
                    val lineStart = maxOf(start, layout.getLineStart(line))
                    val lineEndExclusive = minOf(endExclusive, layout.getLineEnd(line, visibleEnd = true))
                    if (lineEndExclusive <= lineStart) continue
                    val firstBox = layout.getBoundingBox(lineStart)
                    val lastBox = layout.getBoundingBox(lineEndExclusive - 1)
                    val left = (minOf(firstBox.left, lastBox.left) - padX).coerceAtLeast(0f)
                    val right = maxOf(firstBox.right, lastBox.right) + padX
                    val top = minOf(firstBox.top, lastBox.top) + insetY
                    val bottom = maxOf(firstBox.bottom, lastBox.bottom) - insetY
                    if (right > left && bottom > top) {
                        drawRoundRect(
                            color = emphasisColor,
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            cornerRadius = radius,
                        )
                    }
                }
            }
        }

        if (linkRanges.isNotEmpty() && dashEffect != null) {
            val strokePx = 1.3.dp.toPx()
            for (range in linkRanges) {
                val start = range.start.coerceIn(0, textLen - 1)
                val endExclusive = range.end.coerceIn(start + 1, textLen)
                val startLine = layout.getLineForOffset(start)
                val endLine = layout.getLineForOffset(endExclusive - 1)
                for (line in startLine..endLine) {
                    val lineStart = maxOf(start, layout.getLineStart(line))
                    val lineEndExclusive = minOf(endExclusive, layout.getLineEnd(line, visibleEnd = true))
                    if (lineEndExclusive <= lineStart) continue
                    val firstBox = layout.getBoundingBox(lineStart)
                    val lastBox = layout.getBoundingBox(lineEndExclusive - 1)
                    val left = minOf(firstBox.left, lastBox.left)
                    val right = maxOf(firstBox.right, lastBox.right)
                    val y = maxOf(firstBox.bottom, lastBox.bottom) - 1.dp.toPx()
                    if (right > left) {
                        drawLine(
                            color = dottedLinkColor,
                            start = Offset(left, y),
                            end = Offset(right, y),
                            strokeWidth = strokePx,
                            pathEffect = dashEffect,
                        )
                    }
                }
            }
        }
    }
    ColorDetailSheetHost {
        Text(
            text = annotated,
            inlineContent = result.inlineContent,
            style = style,
            onTextLayout = { if (hasDecorations) textLayoutResult = InlineDecorationLayout(annotated, it) },
            modifier = textModifier
        )
    }
}



@Composable
private fun rememberAsyncFormattedInlineText(
    text: String,
    isStrikethrough: Boolean,
    isDark: Boolean,
    palette: ChatContentColors,
    density: Density,
    hasCommitHandler: Boolean,
    muted: Boolean,
    inlinePillsEnabled: Boolean,
): FormattedInlineResult {
    val latestText by rememberUpdatedState(text)
    val asyncResult by produceState(
        initialValue = remember(isStrikethrough, isDark) {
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
        muted,
        inlinePillsEnabled
    ) {
        snapshotFlow { latestText }
            .conflate()
            .collect { targetText ->
                val hit = MarkdownTextCache.peekOrPlain(
                    text = targetText,
                    isStrikethrough = isStrikethrough,
                    isDark = isDark,
                    density = density,
                    hasCommitHandler = hasCommitHandler,
                    muted = muted,
                    palette = palette,
                    inlinePillsEnabled = inlinePillsEnabled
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
                            palette = palette,
                            inlinePillsEnabled = inlinePillsEnabled
                        )
                    }
                    value = computed
                    // Cache immediately when targetText is still current (no newer streaming token arrived),
                    // so paragraphs scrolled past during a fast fling hit cache synchronously on scroll-back.
                    if (targetText == latestText) {
                        MarkdownTextCache.put(
                            text = targetText,
                            isStrikethrough = isStrikethrough,
                            isDark = isDark,
                            density = density,
                            hasCommitHandler = hasCommitHandler,
                            muted = muted,
                            palette = palette,
                            inlinePillsEnabled = inlinePillsEnabled,
                            result = computed
                        )
                    }
                }
            }
    }
    return asyncResult
}

private fun strikethroughColor(isDark: Boolean): Color =
    if (isDark) Color(0xFFA1A1AA) else Color(0xFF52525B)

private fun appendInlineCodeEmphasis(
    builder: AnnotatedString.Builder,
    content: String,
) {
    if (content.isEmpty()) return
    builder.append("\u200A")
    builder.pushStringAnnotation(tag = INLINE_EMPHASIS_TAG, annotation = "1")
    builder.pushStyle(
        SpanStyle(
            fontWeight = FontWeight.Medium,
            fontSize = 0.91.em,
        )
    )
    builder.append("\u2009$content\u2009")
    builder.pop()
    builder.pop()
    builder.append("\u200A")
}

private fun appendDottedWebLink(
    builder: AnnotatedString.Builder,
    displayLabel: String,
    targetUrl: String,
) {
    val safeUrl = targetUrl.trim()
    if (safeUrl.isEmpty()) {
        builder.append(displayLabel)
        return
    }
    builder.pushLink(LinkAnnotation.Url(url = safeUrl))
    builder.pushStringAnnotation(tag = DOTTED_LINK_TAG, annotation = safeUrl)
    builder.append(displayLabel)
    builder.pop()
    builder.pop()
}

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
    palette: ChatContentColors,
    inlinePillsEnabled: Boolean = true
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
        palette = palette,
        inlinePillsEnabled = inlinePillsEnabled
    )
    builder.append(nested.annotatedString)
    inlineContentMap.putAll(nested.inlineContent)
}

private fun appendResolvedLinkPill(
    builder: AnnotatedString.Builder,
    linkTitle: String,
    linkUrl: String,
    isConversation: Boolean,
    isFile: Boolean,
    isDark: Boolean,
    muted: Boolean,
    density: Density?,
    fileLinkHandler: FileLinkHandler?,
    inlineContentMap: MutableMap<String, InlineTextContent>,
    inlinePillsEnabled: Boolean = true
) {
    if (isConversation) {
        val convId = linkUrl.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
        val displayLabel = if (linkTitle.isNotBlank() && !linkTitle.startsWith("conversation://", ignoreCase = true)) {
            linkTitle
        } else {
            "Chat #${convId.take(8)}"
        }
        if (inlinePillsEnabled) {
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
        } else {
            builder.append(displayLabel)
        }
    } else if (isFile) {
        val cleanPath = linkUrl.removePrefix("file://").substringBefore("#")
        val fileName = java.io.File(cleanPath).name.ifBlank { cleanPath }
        val displayLabel = if (linkTitle.isBlank() || linkTitle.startsWith("file://", ignoreCase = true) || linkTitle.startsWith("/")) {
            fileName
        } else {
            linkTitle
        }
        if (inlinePillsEnabled) {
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
            appendInlineCodeEmphasis(builder, displayLabel)
        }
    } else {
        val displayLabel = linkTitle.ifBlank { linkUrl }
        if (inlinePillsEnabled) {
            appendWebPill(
                builder = builder,
                displayLabel = displayLabel,
                targetUrl = linkUrl,
                isDark = isDark,
                muted = muted,
                density = density,
                fileLinkHandler = fileLinkHandler,
                inlineContentMap = inlineContentMap
            )
        } else {
            appendDottedWebLink(builder, displayLabel, linkUrl)
        }
    }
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
    palette: ChatContentColors = ChatPaletteSettings.colors(isDark),
    inlinePillsEnabled: Boolean = true
): FormattedInlineResult {
    val builder = AnnotatedString.Builder()
    val inlineContentMap = mutableMapOf<String, InlineTextContent>()

    if (globalStrikethrough) {
        builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)))
    }

    // Pre-process <br> tags and unwrap redundant outer brackets around inline reference pills
    val normalizedText = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text
    val cleanText = if (depth == 0 && inlinePillsEnabled) unwrapParenthesizedReferencePills(normalizedText) else normalizedText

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
            appendResolvedLinkPill(
                builder = builder,
                linkTitle = linkTitle,
                linkUrl = linkUrl,
                isConversation = isConversation,
                isFile = isFile,
                isDark = isDark,
                muted = muted,
                density = density,
                fileLinkHandler = fileLinkHandler,
                inlineContentMap = inlineContentMap,
                inlinePillsEnabled = inlinePillsEnabled
            )
        } else if (fullMatch.startsWith("<a", ignoreCase = true)) {
            // HTML Link <a href="url">title</a>
            val linkUrl = matcher.group(5) ?: ""
            val linkTitle = matcher.group(6) ?: ""
            val isConversation = linkUrl.startsWith("conversation://", ignoreCase = true)
            val isFile = linkUrl.startsWith("file://", ignoreCase = true) || linkUrl.startsWith("/")
            appendResolvedLinkPill(
                builder = builder,
                linkTitle = linkTitle,
                linkUrl = linkUrl,
                isConversation = isConversation,
                isFile = isFile,
                isDark = isDark,
                muted = muted,
                density = density,
                fileLinkHandler = fileLinkHandler,
                inlineContentMap = inlineContentMap,
                inlinePillsEnabled = inlinePillsEnabled
            )
        } else if (fullMatch.startsWith("<") && fullMatch.endsWith(">") && WEB_LINK.matches(fullMatch.substring(1, fullMatch.length - 1))) {
            val target = fullMatch.substring(1, fullMatch.length - 1)
            if (inlinePillsEnabled) {
                appendWebPill(builder, target, target, isDark, muted, density, fileLinkHandler, inlineContentMap)
            } else {
                appendDottedWebLink(builder, target, target)
            }
        } else if (WEB_LINK.matches(fullMatch)) {
            val target = trimBareWebLink(fullMatch)
            if (inlinePillsEnabled) {
                appendWebPill(builder, target, target, isDark, muted, density, fileLinkHandler, inlineContentMap)
            } else {
                appendDottedWebLink(builder, target, target)
            }
            builder.append(fullMatch.substring(target.length))
        } else if (fullMatch.startsWith("conversation://", ignoreCase = true)) {
            // Bare conversation link
            val convId = fullMatch.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
            val displayLabel = "Chat #${convId.take(8)}"
            if (inlinePillsEnabled) {
                appendConversationPill(builder, displayLabel, convId, isDark, muted, density, fileLinkHandler, inlineContentMap)
            } else {
                builder.append(displayLabel)
            }
        } else if (GIT_HASH.matches(fullMatch)) {
            if (!inlinePillsEnabled) {
                builder.append(fullMatch)
            } else if (!hasCommitHandler) {
                appendInlineCodeEmphasis(builder, fullMatch)
            } else {
                appendReferencePill(builder, fullMatch, fullMatch, isDark, muted, openCommit = fileLinkHandler?.onOpenCommit,
                    isCommit = true, density = density, fileLinkHandler = fileLinkHandler, inlineContentMap = inlineContentMap)
            }
        } else if (FILE_URI_REFERENCE.matches(fullMatch) || ARTIFACT_PATH.matches(fullMatch) || PROJECT_REFERENCE.matches(fullMatch)) {
            // Bare file link
            val reference = if (FILE_URI_REFERENCE.matches(fullMatch)) trimBareWebLink(fullMatch) else fullMatch
            if (inlinePillsEnabled) {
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
            } else {
                builder.append(reference)
            }
            builder.append(fullMatch.substring(reference.length))
        } else if ((fullMatch.startsWith("`") && fullMatch.endsWith("`")) || fullMatch.startsWith("<code", ignoreCase = true)) {
            // Inline code `...` or <code>...</code> with Color Swatch preview support
            val codeContent = if (fullMatch.startsWith("`")) fullMatch.removeSurrounding("`") else fullMatch.replace(HTML_TAG_REGEX, "")
            val parsedColor = parseHexOrRgbColor(codeContent)
            val fileCandidate = codeContent.trim()
            val isFileReference = (fileCandidate.startsWith("/") && !fileCandidate.startsWith("//") &&
                fileCandidate.indexOf('/', 1) > 1 && !fileCandidate.contains('\n')) || ARTIFACT_PATH.matches(fileCandidate) || PROJECT_REFERENCE.matches(fileCandidate) ||
                FILE_URI_REFERENCE.matches(fileCandidate)
            if (WEB_LINK.matches(fileCandidate)) {
                if (inlinePillsEnabled) {
                    appendWebPill(builder, fileCandidate, fileCandidate, isDark, muted, density, fileLinkHandler, inlineContentMap)
                } else {
                    appendDottedWebLink(builder, fileCandidate, fileCandidate)
                }
            } else if (inlinePillsEnabled && GIT_HASH.matches(fileCandidate) && hasCommitHandler) {
                appendReferencePill(builder, fileCandidate, fileCandidate, isDark, muted,
                    openCommit = fileLinkHandler?.onOpenCommit, isCommit = true, density = density, fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap)
            } else if (inlinePillsEnabled && isFileReference) {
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
            } else if (inlinePillsEnabled && parsedColor != null) {
                appendColorSwatchPill(
                    builder = builder,
                    codeContent = codeContent,
                    parsedColor = parsedColor,
                    isDark = isDark,
                    muted = muted,
                    density = density,
                    inlineContentMap = inlineContentMap,
                )
            } else {
                appendInlineCodeEmphasis(builder, codeContent)
            }
        } else if ((fullMatch.startsWith("$") && fullMatch.endsWith("$") && fullMatch.length > 2) || (fullMatch.startsWith("\\(") && fullMatch.endsWith("\\)"))) {
            // Native JLatexMath Inline Math
            val mathContent = if (fullMatch.startsWith("$")) fullMatch.removePrefix("$").removeSuffix("$").removePrefix("$").removeSuffix("$").trim()
            else fullMatch.removePrefix("\\(").removeSuffix("\\)").trim()

            val mathId = "inline_math_${inlineContentMap.size}"
            val textSizePx = if (density != null) with(density) { 14.5.sp.toPx() } else 38f
            val baseColor = ThemeManager.colorsOf(ThemeManager.themeFor(isDark)).onBackground.toArgb()

            // \ce{...} / \pu{...} chemistry rewritten into plain LaTeX (Settings → STEM & diagrams), kept one colour
            val texMath = if (com.agclio.data.render.RenderBundle.isActive(com.agclio.data.render.RenderComponent.CHEM))
                com.agclio.data.render.ChemNotation.expand(mathContent) else mathContent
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
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("___") && fullMatch.endsWith("___") && fullMatch.length >= 6) {
            // Bold Italic ___...___
            val content = fullMatch.removeSurrounding("___")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("**") && fullMatch.endsWith("**") && fullMatch.length >= 4) {
            // Bold **...**
            val content = fullMatch.removeSurrounding("**")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("__") && fullMatch.endsWith("__") && fullMatch.length >= 4) {
            // Bold __...__
            val content = fullMatch.removeSurrounding("__")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("<b", ignoreCase = true) || fullMatch.startsWith("<strong", ignoreCase = true)) {
            // HTML Bold <b>...</b> or <strong>...</strong>
            val content = fullMatch.replace(HTML_TAG_REGEX, "")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("~~") && fullMatch.endsWith("~~") && fullMatch.length >= 4) {
            // Strikethrough ~~...~~
            val content = fullMatch.removeSurrounding("~~")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("<u", ignoreCase = true)) {
            // HTML Underline <u>...</u>
            val content = fullMatch.replace(HTML_TAG_REGEX, "")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.Underline))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("*") && fullMatch.endsWith("*") && fullMatch.length >= 2) {
            // Italic *...*
            val content = fullMatch.removeSurrounding("*")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("_") && fullMatch.endsWith("_") && fullMatch.length >= 2) {
            // Italic _..._
            val content = fullMatch.removeSurrounding("_")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("<i", ignoreCase = true) || fullMatch.startsWith("<em", ignoreCase = true)) {
            // HTML Italic <i>...</i> or <em>...</em>
            val content = fullMatch.replace(HTML_TAG_REGEX, "")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("<s", ignoreCase = true) || fullMatch.startsWith("<del", ignoreCase = true) || fullMatch.startsWith("<strike", ignoreCase = true)) {
            // HTML Strikethrough <s>, <del>, <strike>
            val content = fullMatch.replace(HTML_TAG_REGEX, "")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikethroughColor(isDark)))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, hasCommitHandler, inlineContentMap, depth, muted, palette, inlinePillsEnabled)
            builder.pop()
        } else if (fullMatch.startsWith("<kbd", ignoreCase = true)) {
            // HTML Keyboard Key <kbd>key</kbd>
            val content = fullMatch.replace(HTML_TAG_REGEX, "").trim()
            builder.pushStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    background = com.agclio.theme.AppColors.fill,
                    color = com.agclio.theme.AppColors.onBackground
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


private data class InlineDecorationLayout(val source: AnnotatedString, val layout: TextLayoutResult)

// Check the exact authored text/annotations captured by onTextLayout and the
// actual layout text. Compose may add link interaction styling to layoutInput's
// annotated string; comparing those framework-added spans to the authored
// annotations would suppress valid link decorations.
internal fun inlineDecorationLayoutMatches(text: AnnotatedString, measuredSource: AnnotatedString, layoutText: AnnotatedString): Boolean =
    text.isNotEmpty() && text == measuredSource && text.text == layoutText.text
