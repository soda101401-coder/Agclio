package ai.antigem.ui.components

import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

private val proseParser = Parser.builder()
    .extensions(listOf(TablesExtension.create(), TaskListItemsExtension.create()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
    .build()

private val alertMarker = Regex("^\\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION|INFO)\\][ \\t]*", RegexOption.IGNORE_CASE)

internal fun parseMarkdownProse(lines: List<String>): List<MarkdownBlock> {
    val document = proseParser.parse(lines.joinToString("\n"))
    return buildList {
        val adapter = MarkdownProseAdapter(lines, this)
        document.children().forEach { adapter.append(it) }
    }
}

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

private class MarkdownProseAdapter(
    private val lines: List<String>,
    private val result: MutableList<MarkdownBlock>
) {
    private fun source(node: Node): String = node.sourceSpans.joinToString("\n") { span ->
        val line = lines[span.lineIndex]
        line.substring(span.columnIndex, (span.columnIndex + span.length).coerceAtMost(line.length))
    }

    private fun inline(node: Node): String {
        val children = node.children().toList()
        val first = children.firstOrNull()?.sourceSpans?.firstOrNull()
        val last = children.lastOrNull()?.sourceSpans?.lastOrNull()
        if (first == null || last == null) return source(node).trim()
        val spans = node.sourceSpans.associateBy { it.lineIndex }
        return (first.lineIndex..last.lineIndex).joinToString("\n") { index ->
            val line = lines[index]
            val start = if (index == first.lineIndex) first.columnIndex else spans[index]?.columnIndex ?: 0
            val end = if (index == last.lineIndex) last.columnIndex + last.length else line.length
            line.substring(start.coerceAtMost(line.length), end.coerceAtMost(line.length))
        }
    }

    fun append(node: Node, depth: Int = 0) {
        when (node) {
            is Heading -> {
                val text = inline(node)
                if (alertMarker.containsMatchIn(text)) {
                    appendText(text, quoted = false)
                } else {
                    result += MarkdownBlock.Header(node.level, text)
                }
            }
            is Paragraph -> appendText(inline(node), quoted = false)
            is BlockQuote -> appendText(
                source(node).lineSequence().joinToString("\n") { it.trimStart().removePrefix(">").trimStart() },
                quoted = true
            )
            is ListBlock -> appendList(node, depth)
            is ThematicBreak -> result += MarkdownBlock.HorizontalRule
            is IndentedCodeBlock -> result += MarkdownBlock.Code("", node.literal.removeSuffix("\n"))
            is FencedCodeBlock -> result += MarkdownBlock.Code(node.info.orEmpty(), node.literal.removeSuffix("\n"))
            is TableBlock -> appendTable(node)
            is LinkReferenceDefinition -> Unit
            else -> source(node).takeIf(String::isNotBlank)?.let { result += MarkdownBlock.Paragraph(it) }
        }
    }

    private fun appendText(text: String, quoted: Boolean) {
        val marker = alertMarker.find(text)
        result += when {
            marker != null -> {
                val name = marker.groupValues[1].uppercase()
                val type = if (name == "INFO") AlertType.NOTE else AlertType.valueOf(name)
                MarkdownBlock.Alert(type, text = text.substring(marker.range.last + 1).trim())
            }
            quoted -> MarkdownBlock.Blockquote(text.trim())
            else -> MarkdownBlock.Paragraph(text)
        }
    }

    private fun appendList(list: ListBlock, depth: Int) {
        val indent = depth.coerceAtMost(5)
        val ordered = list as? OrderedList
        list.children().forEachIndexed { index, item ->
            val marker = item.firstChild as? TaskListItemMarker
            val first = marker?.next ?: item.firstChild
            val paragraph = first as? Paragraph
            val text = paragraph?.let(::inline).orEmpty()
            val content = if (marker != null) text.replaceFirst(Regex("^\\[[ xX]\\][ \\t]+"), "") else text
            result += when {
                marker != null -> MarkdownBlock.Task(marker.isChecked, content, indent)
                ordered != null -> MarkdownBlock.Numbered(
                    "${(ordered.markerStartNumber ?: 1) + index}${ordered.markerDelimiter ?: "."}", content, indent
                )
                list is BulletList -> MarkdownBlock.Bullet(indent, content)
                else -> error("Unexpected Markdown list node")
            }
            generateSequence(if (paragraph != null) paragraph.next else first) { it.next }.forEach {
                append(it, depth + 1)
            }
        }
    }

    private fun appendTable(table: TableBlock) {
        val sections = table.children().toList()
        val header = sections.filterIsInstance<TableHead>().firstOrNull()?.firstChild ?: return
        val cells = header.children().filterIsInstance<TableCell>().toList()
        fun cellText(cell: TableCell): String = source(cell).trim().replace("\\|", "|")
        val rows = sections.filterIsInstance<TableBody>().flatMap { body ->
            body.children().map { row -> row.children().filterIsInstance<TableCell>().map(::cellText).toList() }.toList()
        }
        result += MarkdownBlock.Table(cells.map(::cellText), rows, cells.map { cell ->
            when (cell.alignment) {
                TableCell.Alignment.CENTER -> TableAlignment.CENTER
                TableCell.Alignment.RIGHT -> TableAlignment.RIGHT
                else -> TableAlignment.LEFT
            }
        })
    }
}
