package ai.antigem.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import java.net.URI

/**
 * Dual-track clipboard payload: clean reading-mode plain text (for WeChat/SMS/plain inputs)
 * paired with semantic HTML (for Feishu/Notion/Word/Notes/Excel/Google Sheets).
 */
data class ReadingClipboardPayload(
    val plainText: String,
    val htmlText: String
)

private val LINK_MD_REGEX = Regex("""\[([^\]]+)\]\(([^)\s]+)\)""")
private val IMAGE_MD_REGEX = Regex("""!\[([^\]]*)\]\(([^)\s]+)\)""")
private val BOLD_ASTERISK_REGEX = Regex("""\*\*(.+?)\*\*""")
private val BOLD_UNDERSCORE_REGEX = Regex("""__(.+?)__""")
private val STRIKE_REGEX = Regex("""~~(.+?)~~""")
private val INLINE_CODE_REGEX = Regex("""`([^`]+)`""")
private val ITALIC_ASTERISK_REGEX = Regex("""(?<!\*)\*(?!\s)(.+?)(?<!\s)\*(?!\*)""")
private val HORIZONTAL_WS_REGEX = Regex("""[ \t]{2,}""")

/**
 * Removes Unicode replacement placeholders (`\uFFFD` from Compose InlineTextContent)
 * and zero-width artifacts, returning clean human-readable text.
 */
fun sanitizeCopiedText(raw: String): String = raw
    .replace("\uFFFD", "")
    .replace("\u200B", "")
    .replace("\uFEFF", "")
    .replace("\r\n", "\n")
    .replace('\r', '\n')

/** Strips inline Markdown markers into clean reading-mode plain text. */
fun stripInlineMarkdownForReading(raw: String): String {
    var s = sanitizeCopiedText(raw)
    s = IMAGE_MD_REGEX.replace(s) { it.groupValues[1].ifBlank { it.groupValues[2] } }
    s = LINK_MD_REGEX.replace(s) { it.groupValues[1] }
    s = INLINE_CODE_REGEX.replace(s) { it.groupValues[1] }
    s = BOLD_ASTERISK_REGEX.replace(s) { it.groupValues[1] }
    s = BOLD_UNDERSCORE_REGEX.replace(s) { it.groupValues[1] }
    s = STRIKE_REGEX.replace(s) { it.groupValues[1] }
    s = ITALIC_ASTERISK_REGEX.replace(s) { it.groupValues[1] }
    return s.lines().joinToString("\n") { line ->
        HORIZONTAL_WS_REGEX.replace(line.trimEnd(), " ")
    }.trim()
}

private fun escapeHtml(text: String): String = buildString(text.length + 16) {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(ch)
        }
    }
}

/** Keep markup formatting out of URL attributes; only link to ordinary web hosts. */
fun inlineMarkdownToHtml(raw: String): String {
    val text = sanitizeCopiedText(raw)
    return buildString {
        var cursor = 0
        for (match in LINK_MD_REGEX.findAll(text)) {
            val image = match.range.first > cursor && text[match.range.first - 1] == '!'
            val end = if (image) match.range.first - 1 else match.range.first
            append(inlineTextToHtml(text.substring(cursor, end)))
            val label = inlineTextToHtml(match.groupValues[1])
            val target = match.groupValues[2]
            val uri = runCatching { URI(target) }.getOrNull()
            if (!image && !uri?.host.isNullOrBlank() &&
                (uri?.scheme.equals("https", true) || uri?.scheme.equals("http", true))
            ) {
                append("<a href=\"").append(escapeHtml(target)).append("\">").append(label).append("</a>")
            } else {
                append(label)
            }
            cursor = match.range.last + 1
        }
        append(inlineTextToHtml(text.substring(cursor)))
    }
}

private fun inlineTextToHtml(text: String): String {
    var s = escapeHtml(text)
    s = INLINE_CODE_REGEX.replace(s) { "<code>${it.groupValues[1]}</code>" }
    s = IMAGE_MD_REGEX.replace(s) { it.groupValues[1].ifBlank { it.groupValues[2] } }
    s = BOLD_ASTERISK_REGEX.replace(s) { "<strong>${it.groupValues[1]}</strong>" }
    s = BOLD_UNDERSCORE_REGEX.replace(s) { "<strong>${it.groupValues[1]}</strong>" }
    s = STRIKE_REGEX.replace(s) { "<del>${it.groupValues[1]}</del>" }
    s = ITALIC_ASTERISK_REGEX.replace(s) { "<em>${it.groupValues[1]}</em>" }
    return s.replace("\n", "<br>")
}

private fun cleanTableCell(raw: String): String = stripInlineMarkdownForReading(raw)
    .replace("\n", " ")
    .replace("\t", " ")
    .trim()

/**
 * Formats a Markdown table as dual-track TSV (for Excel/Sheets/WeChat) + HTML `<table>`
 * (for Feishu/Notion/Word/Notes/Sheets), preventing vertical cell scatter and `\uFFFD` noise.
 */
fun formatTableForClipboard(table: MarkdownBlock.Table): ReadingClipboardPayload {
    val numCols = maxOf(
        table.headers.size,
        table.rows.maxOfOrNull { it.size } ?: 0,
        table.alignments.size
    )
    if (numCols == 0) return ReadingClipboardPayload("", "")

    fun padRow(row: List<String>): List<String> =
        if (row.size < numCols) row + List(numCols - row.size) { "" } else row.take(numCols)

    val tsvLines = mutableListOf<String>()
    val html = StringBuilder("<table>")

    if (table.headers.isNotEmpty()) {
        val headers = padRow(table.headers)
        tsvLines += headers.joinToString("\t") { cleanTableCell(it) }
        html.append("<thead><tr>")
        headers.forEach { cell ->
            html.append("<th>").append(inlineMarkdownToHtml(cell.replace("\n", " "))).append("</th>")
        }
        html.append("</tr></thead>")
    }

    if (table.rows.isNotEmpty()) {
        html.append("<tbody>")
        table.rows.forEach { rawRow ->
            val row = padRow(rawRow)
            tsvLines += row.joinToString("\t") { cleanTableCell(it) }
            html.append("<tr>")
            row.forEach { cell ->
                html.append("<td>").append(inlineMarkdownToHtml(cell.replace("\n", " "))).append("</td>")
            }
            html.append("</tr>")
        }
        html.append("</tbody>")
    }
    html.append("</table>")

    return ReadingClipboardPayload(
        plainText = tsvLines.joinToString("\n"),
        htmlText = html.toString()
    )
}

/**
 * Converts a full Markdown reply or block into a reading-mode dual-track clipboard payload.
 * Prose/lists/quotes/tables become clean readable text + semantic HTML; code/math keep exact source.
 */
fun formatMarkdownForReadingClipboard(markdown: String): ReadingClipboardPayload {
    if (markdown.isBlank()) return ReadingClipboardPayload("", "")
    val blocks = parseMarkdownBlocks(markdown)
    if (blocks.isEmpty()) {
        val clean = stripInlineMarkdownForReading(markdown)
        return ReadingClipboardPayload(clean, "<p>${inlineMarkdownToHtml(markdown)}</p>")
    }

    val plainParts = mutableListOf<String>()
    val htmlParts = mutableListOf<String>()

    blocks.forEach { block ->
        when (block) {
            is MarkdownBlock.Paragraph -> {
                val p = stripInlineMarkdownForReading(block.text)
                if (p.isNotBlank()) {
                    plainParts += p
                    htmlParts += "<p>${inlineMarkdownToHtml(block.text)}</p>"
                }
            }
            is MarkdownBlock.Header -> {
                val h = stripInlineMarkdownForReading(block.text)
                if (h.isNotBlank()) {
                    val lvl = block.level.coerceIn(1, 6)
                    plainParts += h
                    htmlParts += "<h$lvl>${inlineMarkdownToHtml(block.text)}</h$lvl>"
                }
            }
            is MarkdownBlock.Bullet -> {
                val indent = "  ".repeat(block.indent.coerceAtLeast(0))
                val item = stripInlineMarkdownForReading(block.text)
                if (item.isNotBlank()) {
                    plainParts += "$indent• $item"
                    htmlParts += "<p>$indent• ${inlineMarkdownToHtml(block.text)}</p>"
                }
            }
            is MarkdownBlock.Numbered -> {
                val indent = "  ".repeat(block.indent.coerceAtLeast(0))
                val item = stripInlineMarkdownForReading(block.text)
                if (item.isNotBlank()) {
                    plainParts += "$indent${block.number} $item"
                    htmlParts += "<p>$indent${escapeHtml(block.number)} ${inlineMarkdownToHtml(block.text)}</p>"
                }
            }
            is MarkdownBlock.Task -> {
                val mark = if (block.isChecked) "[x]" else "[ ]"
                val item = stripInlineMarkdownForReading(block.text)
                if (item.isNotBlank()) {
                    plainParts += "$mark $item"
                    htmlParts += "<p>$mark ${inlineMarkdownToHtml(block.text)}</p>"
                }
            }
            is MarkdownBlock.Blockquote -> {
                val q = stripInlineMarkdownForReading(block.text)
                if (q.isNotBlank()) {
                    plainParts += q
                    htmlParts += "<blockquote>${inlineMarkdownToHtml(block.text)}</blockquote>"
                }
            }
            is MarkdownBlock.Alert -> {
                val body = stripInlineMarkdownForReading(block.text)
                val header = block.title?.takeIf { it.isNotBlank() }?.let { "$it：" }.orEmpty()
                if (body.isNotBlank()) {
                    plainParts += "$header$body"
                    htmlParts += "<blockquote>${escapeHtml(header)}${inlineMarkdownToHtml(block.text)}</blockquote>"
                }
            }
            is MarkdownBlock.Table -> {
                val tbl = formatTableForClipboard(block)
                if (tbl.plainText.isNotBlank()) {
                    plainParts += tbl.plainText
                    htmlParts += tbl.htmlText
                }
            }
            is MarkdownBlock.CopyCard -> {
                val body = sanitizeCopiedText(block.text).trim()
                if (body.isNotBlank()) {
                    plainParts += body
                    htmlParts += "<p>${escapeHtml(body).replace("\n", "<br>")}</p>"
                }
            }
            is MarkdownBlock.Code -> {
                val code = block.code
                if (code.isNotBlank()) {
                    plainParts += code
                    htmlParts += "<pre><code>${escapeHtml(code)}</code></pre>"
                }
            }
            is MarkdownBlock.Math -> {
                val latex = block.latex
                if (latex.isNotBlank()) {
                    plainParts += latex
                    htmlParts += "<pre><code>${escapeHtml(latex)}</code></pre>"
                }
            }
            is MarkdownBlock.Details -> {
                val summary = stripInlineMarkdownForReading(block.summary)
                val body = stripInlineMarkdownForReading(block.body)
                val joined = listOf(summary, body).filter { it.isNotBlank() }.joinToString("\n")
                if (joined.isNotBlank()) {
                    plainParts += joined
                    htmlParts += "<p><strong>${escapeHtml(summary)}</strong><br>${inlineMarkdownToHtml(block.body)}</p>"
                }
            }
            is MarkdownBlock.Mermaid -> {
                val src = block.code
                if (src.isNotBlank()) {
                    plainParts += src
                    htmlParts += "<pre><code>${escapeHtml(src)}</code></pre>"
                }
            }
            is MarkdownBlock.HorizontalRule,
            is MarkdownBlock.Image,
            is MarkdownBlock.Video,
            is MarkdownBlock.Audio,
            is MarkdownBlock.YouTubeVideo,
            is MarkdownBlock.A2Ui,
            is MarkdownBlock.InteractiveUi,
            is MarkdownBlock.MemoryChip,
            is MarkdownBlock.AgentThought,
            is MarkdownBlock.AgentTool,
            is MarkdownBlock.AgentError -> Unit
        }
    }

    val plain = plainParts.joinToString("\n\n").ifBlank { stripInlineMarkdownForReading(markdown) }
    val html = htmlParts.joinToString("").ifBlank { "<p>${inlineMarkdownToHtml(markdown)}</p>" }
    return ReadingClipboardPayload(plainText = plain, htmlText = html)
}

/** Writes clean reading-mode plain text + semantic HTML to the Android system clipboard. */
fun copyReadingMarkdownToClipboard(
    context: Context,
    markdown: String,
    label: String = "Message"
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val payload = formatMarkdownForReadingClipboard(markdown)
    clipboard.setPrimaryClip(ClipData.newHtmlText(label, payload.plainText, payload.htmlText))
}

/** Writes a Markdown table as TSV + HTML `<table>` to the Android system clipboard. */
fun copyTableToClipboard(
    context: Context,
    table: MarkdownBlock.Table,
    label: String = "Table"
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val payload = formatTableForClipboard(table)
    clipboard.setPrimaryClip(ClipData.newHtmlText(label, payload.plainText, payload.htmlText))
}

/** Writes the original text (including raw Markdown, diagnostics and code) to the Android system clipboard. */
fun copyPlainTextToClipboard(
    context: Context,
    text: String,
    label: String = "Text"
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}
