package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI

internal enum class InlinePillKind { FILE, COMMIT, CONVERSATION, WEB }

private val filePillMeasurePaint = ThreadLocal.withInitial {
    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        typeface = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, 500, false)
        } else {
            android.graphics.Typeface.MONOSPACE
        }
    }
}

private val LINE_COL_SUFFIX_REGEX = Regex(""":\d+(?::\d+)?$""")

internal fun compactFileLabel(label: String, density: Density? = null): String {
    val singleLine = label.replace('\n', ' ')
    if (measureUnclampedFilePillWidthSp(singleLine, hasIcon = true, density = density) <= 236f) return singleLine
    val leaf = singleLine.trimEnd('/').substringAfterLast('/')
    return if ('/' in singleLine && leaf.isNotEmpty()) "…/$leaf" else singleLine
}

internal fun webLinkTarget(target: String): String = when {
    target.startsWith("www.", true) -> "https://$target"
    target.startsWith("localhost:", true) || target.startsWith("127.0.0.1:") -> "http://$target"
    else -> target
}

internal fun compactWebLabel(label: String, targetUrl: String): String {
    val clean = label.replace('\n', ' ').trim()
    val looksRawUrl = clean.equals(targetUrl, ignoreCase = true) ||
        clean.startsWith("http://", ignoreCase = true) ||
        clean.startsWith("https://", ignoreCase = true) ||
        clean.startsWith("www.", ignoreCase = true)
    if (!looksRawUrl && clean.isNotEmpty()) return clean
    val normalized = webLinkTarget(targetUrl)
    val host = runCatching { URI(normalized).host }.getOrNull()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    return host ?: clean.ifBlank { targetUrl }
}

internal fun isDirectoryReference(path: String): Boolean {
    if (path.isBlank()) return false
    val withoutQueryOrFragment = path.substringBefore('#').substringBefore('?')
    if (LINE_COL_SUFFIX_REGEX.containsMatchIn(withoutQueryOrFragment)) return false
    val leaf = withoutQueryOrFragment.substringAfterLast('/')
    return leaf.isEmpty() || leaf in setOf(".git", ".cargo", ".github") ||
        ('/' in withoutQueryOrFragment && '.' !in leaf && !PROJECT_REFERENCE.matches(leaf))
}

private fun measureUnclampedFilePillWidthSp(label: String, hasIcon: Boolean = true, density: Density? = null): Float {
    val chromeDp = (if (hasIcon) 17f else 0f) + 16f // icon 13dp + gap 4dp + hPadding 14dp + border/safety 2dp
    val paint = filePillMeasurePaint.get()!!
    if (density != null) {
        paint.textSize = with(density) { 12.2.sp.toPx() }
        val measuredPx = try { paint.measureText(label) } catch (_: Throwable) { 0f }
        val textPx = if (measuredPx > 0f || label.isEmpty()) measuredPx else with(density) { (label.sumOf { if (it.code < 128) 7.3 else 12.2 }.toFloat()).sp.toPx() }
        val totalPx = textPx + with(density) { chromeDp.dp.toPx() }
        return with(density) { totalPx.toSp().value }
    }
    paint.textSize = 12.2f
    val measuredSp = try { paint.measureText(label) } catch (_: Throwable) { 0f }
    val textSp = if (measuredSp > 0f || label.isEmpty()) measuredSp else label.sumOf { if (it.code < 128) 7.3 else 12.2 }.toFloat()
    return textSp + chromeDp
}

private fun estimateFilePillWidthSp(label: String, hasIcon: Boolean = true, density: Density? = null): Float {
    val unclampedSp = measureUnclampedFilePillWidthSp(label, hasIcon, density)
    if (density != null) {
        return with(density) { unclampedSp.sp.toPx().coerceIn(32.dp.toPx(), 236.dp.toPx()).toSp().value }
    }
    return unclampedSp.coerceIn(32f, 236f)
}

internal fun fileTypeIconColor(targetPath: String, isDir: Boolean, isDark: Boolean, fallback: Color): Color {
    if (isDir) return if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
    val clean = targetPath
        .substringBefore('#')
        .substringBefore('?')
        .replace(LINE_COL_SUFFIX_REGEX, "")
        .trimEnd('/')
    val leaf = clean.substringAfterLast('/')
    val ext = when {
        '.' in leaf -> leaf.substringAfterLast('.', "").lowercase()
        leaf.equals("Dockerfile", ignoreCase = true) -> "dockerfile"
        else -> ""
    }
    return when (ext) {
        "kt", "kts" -> if (isDark) Color(0xFFA78BFA) else Color(0xFF7C3AED)
        "md", "markdown", "mdx", "txt", "rst", "docx", "doc" -> if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
        "pdf" -> if (isDark) Color(0xFFF87171) else Color(0xFFDC2626)
        "apk", "aab", "dex", "apks", "xapk" -> if (isDark) Color(0xFF3DDC84) else Color(0xFF15803D)
        "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar" -> if (isDark) Color(0xFFF59E0B) else Color(0xFFB45309)
        "log", "diff", "patch" -> if (isDark) Color(0xFF818CF8) else Color(0xFF4F46E5)
        "html", "htm", "xml", "svg", "pptx", "ppt" -> if (isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
        "css", "scss", "sass", "less" -> if (isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        "js", "mjs", "cjs", "jsx", "ts", "tsx" -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
        "json", "jsonl", "yaml", "yml", "toml", "gradle", "properties", "ini", "conf", "env", "cfg", "lock" ->
            if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
        "csv", "tsv", "xlsx", "xls" -> if (isDark) Color(0xFF34D399) else Color(0xFF059669)
        "sql", "db", "sqlite" -> if (isDark) Color(0xFF22D3EE) else Color(0xFF0891B2)
        "py", "sh", "bash", "zsh", "rs", "go", "java", "c", "cpp", "h",
        "swift", "dart", "vue", "svelte", "rb", "php", "lua", "zig", "proto", "dockerfile" ->
            if (isDark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
        "png", "jpg", "jpeg", "webp", "gif" -> if (isDark) Color(0xFFF472B6) else Color(0xFFDB2777)
        "mp4", "mkv", "mov", "webm", "avi" -> if (isDark) Color(0xFFFB7185) else Color(0xFFE11D48)
        "mp3", "wav", "flac", "ogg", "m4a", "aac" -> if (isDark) Color(0xFFE879F9) else Color(0xFFC026D3)
        else -> fallback
    }
}

/**
 * Renders any clickable inline reference (file, directory, Git commit, conversation, or web link)
 * as a unified neutral full-capsule pill (`AgclioDesign.radii.pill` + `AgclioDesign.borders.hairline`)
 * with a semantic colored icon, clearly separating clickable references from non-clickable inline code.
 */
internal fun appendReferencePill(
    builder: AnnotatedString.Builder,
    displayLabel: String,
    targetPath: String,
    isDark: Boolean,
    muted: Boolean,
    directoryHint: String? = null,
    openCommit: ((String) -> Unit)? = null,
    isCommit: Boolean = openCommit != null,
    kind: InlinePillKind = if (isCommit) InlinePillKind.COMMIT else InlinePillKind.FILE,
    density: Density? = null,
    fileLinkHandler: FileLinkHandler?,
    inlineContentMap: MutableMap<String, InlineTextContent>
) {
    val original = displayLabel.trim()
    if (original.isEmpty()) return
    val trimmed = when (kind) {
        InlinePillKind.COMMIT -> original.take(12)
        InlinePillKind.FILE -> compactFileLabel(original, density)
        InlinePillKind.CONVERSATION -> original.replace('\n', ' ')
        InlinePillKind.WEB -> compactWebLabel(original, targetPath)
    }
    val isDir = kind == InlinePillKind.FILE && isDirectoryReference(targetPath)
    val pillId = "ref_pill_${kind}_${inlineContentMap.size}_${directoryHint}_${targetPath}_${original}"
    val widthSp = estimateFilePillWidthSp(trimmed, hasIcon = true, density = density)
    val alternate = if (kind == InlinePillKind.WEB && original == targetPath) targetPath else original
    builder.appendInlineContent(pillId, alternateText = alternate)
    inlineContentMap[pillId] = InlineTextContent(
        placeholder = Placeholder(
            width = widthSp.sp,
            height = 21.sp,
            placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
        )
    ) {
        val localHandler = LocalFileLinkHandler.current
        val uriHandler = LocalUriHandler.current
        val scheme = MaterialTheme.colorScheme
        val pillShape = RoundedCornerShape(50)
        val bg = scheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.055f)
        val borderColor = scheme.outlineVariant.copy(alpha = if (isDark) 0.32f else 0.40f)
        val fg = if (muted) scheme.onSurface.copy(alpha = 0.72f) else scheme.onSurface
        val baseIconTint = when (kind) {
            InlinePillKind.FILE -> fileTypeIconColor(targetPath, isDir, isDark, scheme.onSurfaceVariant)
            InlinePillKind.COMMIT -> if (isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
            InlinePillKind.CONVERSATION -> if (isDark) Color(0xFF22D3EE) else Color(0xFF0891B2)
            InlinePillKind.WEB -> if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
        }
        val iconTint = if (muted) baseIconTint.copy(alpha = 0.65f) else baseIconTint
        val iconVector = when (kind) {
            InlinePillKind.FILE -> if (isDir) PhosphorDuotoneIcons.Folder else PhosphorDuotoneIcons.FileText
            InlinePillKind.COMMIT -> DsRoundedIcons.Branch
            InlinePillKind.CONVERSATION -> DsRoundedIcons.Chat
            InlinePillKind.WEB -> DsRoundedIcons.Globe
        }
        val useMonospace = kind == InlinePillKind.FILE || kind == InlinePillKind.COMMIT
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Row(
                modifier = Modifier
                    .clip(pillShape)
                    .background(bg)
                    .border(AgclioDesign.borders.hairline, borderColor, pillShape)
                    .clickable {
                        when (kind) {
                            InlinePillKind.COMMIT -> {
                                (openCommit ?: localHandler.onOpenCommit ?: ActiveFileLinkHandlerHolder.current?.onOpenCommit)
                                    ?.invoke(targetPath)
                            }
                            InlinePillKind.CONVERSATION -> {
                                val handler = fileLinkHandler ?: localHandler
                                (handler.onOpenConversation ?: ActiveFileLinkHandlerHolder.current?.onOpenConversation)
                                    ?.invoke(targetPath)
                            }
                            InlinePillKind.WEB -> {
                                runCatching { uriHandler.openUri(webLinkTarget(targetPath)) }
                            }
                            InlinePillKind.FILE -> {
                                val handler = fileLinkHandler ?: localHandler
                                val contextual = handler.onOpenFileInDirectory ?: ActiveFileLinkHandlerHolder.current?.onOpenFileInDirectory
                                if (contextual != null && directoryHint != null) contextual(targetPath, directoryHint)
                                else handler.onOpenFile(targetPath)
                            }
                        }
                    }
                    .padding(horizontal = 7.dp, vertical = 1.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = trimmed,
                    color = fg,
                    fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.2.sp,
                    lineHeight = 15.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

internal fun appendConversationPill(
    builder: AnnotatedString.Builder,
    displayLabel: String,
    convId: String,
    isDark: Boolean,
    muted: Boolean,
    density: Density?,
    fileLinkHandler: FileLinkHandler?,
    inlineContentMap: MutableMap<String, InlineTextContent>,
) = appendReferencePill(
    builder = builder,
    displayLabel = displayLabel,
    targetPath = convId,
    isDark = isDark,
    muted = muted,
    kind = InlinePillKind.CONVERSATION,
    density = density,
    fileLinkHandler = fileLinkHandler,
    inlineContentMap = inlineContentMap,
)

internal fun appendWebPill(
    builder: AnnotatedString.Builder,
    displayLabel: String,
    targetUrl: String,
    isDark: Boolean,
    muted: Boolean,
    density: Density?,
    fileLinkHandler: FileLinkHandler?,
    inlineContentMap: MutableMap<String, InlineTextContent>,
) = appendReferencePill(
    builder = builder,
    displayLabel = displayLabel,
    targetPath = targetUrl,
    isDark = isDark,
    muted = muted,
    kind = InlinePillKind.WEB,
    density = density,
    fileLinkHandler = fileLinkHandler,
    inlineContentMap = inlineContentMap,
)
