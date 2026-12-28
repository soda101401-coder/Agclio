package com.agclio.ui.components

data class OfficeSheetData(
    val name: String,
    val rows: List<List<String>>
)

internal fun extractOfficeDocumentTitle(markdown: String, fallback: String): String {
    val heading = markdown.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("#") }
        ?.trimStart('#')
        ?.trim()
    if (!heading.isNullOrBlank()) return heading.take(36)
    val firstLine = markdown.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith("|") && !it.startsWith("```") }
        ?.replace(Regex("[*_`~\\[\\]]"), "")
        ?.trim()
    return firstLine?.take(32)?.ifBlank { fallback } ?: fallback
}

internal fun extractOfficeSheets(raw: String, language: String = ""): List<OfficeSheetData> {
    val markdownSheets = extractMarkdownTables(raw)
    if (markdownSheets.isNotEmpty()) return markdownSheets
    val normalizedLang = language.trim().lowercase()
    val delimiter = when (normalizedLang) {
        "tsv" -> '\t'
        "csv" -> ','
        else -> {
            val sample = raw.lineSequence().firstOrNull { it.isNotBlank() && !it.trim().startsWith("#") }.orEmpty()
            when {
                sample.contains('\t') -> '\t'
                sample.contains(',') -> ','
                else -> return emptyList()
            }
        }
    }
    val rows = raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("```") }
        .map { parseDelimitedRow(it, delimiter) }
        .filter { it.size >= 2 }
        .toList()
    if (rows.size < 2) return emptyList()
    val maxCols = rows.maxOf { it.size }
    val normalized = rows.map { row ->
        if (row.size < maxCols) row + List(maxCols - row.size) { "" } else row.take(maxCols)
    }
    val sheetTitle = extractOfficeDocumentTitle(raw, "Sheet1").take(20)
    return listOf(OfficeSheetData(name = sheetTitle, rows = normalized))
}

private fun parseDelimitedRow(line: String, delimiter: Char): List<String> {
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        when {
            ch == '"' -> {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    current.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            }
            ch == delimiter && !inQuotes -> {
                cells.add(current.toString().trim())
                current.setLength(0)
            }
            else -> current.append(ch)
        }
        i++
    }
    cells.add(current.toString().trim())
    return cells
}

private val TABLE_SEPARATOR_REGEX = Regex("""^\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?$""")

internal fun extractMarkdownTables(markdown: String): List<OfficeSheetData> {
    val lines = markdown.lines()
    val result = mutableListOf<OfficeSheetData>()
    var lastHeading: String? = null
    var inCodeBlock = false
    var i = 0

    while (i < lines.size) {
        val trimmed = lines[i].trim()
        if (trimmed.startsWith("```")) {
            inCodeBlock = !inCodeBlock
            i++
            continue
        }
        if (inCodeBlock) {
            i++
            continue
        }
        if (trimmed.startsWith("#")) {
            lastHeading = trimmed.trimStart('#').trim().take(20).ifBlank { null }
            i++
            continue
        }
        if (i + 1 < lines.size &&
            trimmed.contains("|") &&
            TABLE_SEPARATOR_REGEX.matches(lines[i + 1].trim())
        ) {
            val header = splitMarkdownRow(trimmed)
            val rows = mutableListOf<List<String>>()
            rows.add(header)
            i += 2
            while (i < lines.size) {
                val rowLine = lines[i].trim()
                if (!rowLine.contains("|") || rowLine.isBlank()) break
                val cells = splitMarkdownRow(rowLine)
                if (cells.isEmpty()) break
                rows.add(cells)
                i++
            }
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            if (maxCols > 0 && rows.size >= 2) {
                val normalized = rows.map { row ->
                    if (row.size < maxCols) row + List(maxCols - row.size) { "" } else row
                }
                val sheetName = lastHeading ?: "工作表 ${result.size + 1}"
                result.add(OfficeSheetData(name = sheetName, rows = normalized))
                lastHeading = null
            }
            continue
        }
        i++
    }
    return result
}

private fun splitMarkdownRow(line: String): List<String> {
    val stripped = line.trim().removePrefix("|").removeSuffix("|")
    return stripped.split("|").map { cell ->
        cell.trim()
            .replace(Regex("\\*\\*(.*?)\\*\\*"), "$1")
            .replace(Regex("`([^`]*)`"), "$1")
    }
}

internal fun defaultStarterSheets(): List<OfficeSheetData> = listOf(
    OfficeSheetData(
        name = "工作表 1",
        rows = listOf(
            listOf("项目", "数量", "单价", "小计"),
            listOf("条目 1", "1", "100", "=B2*C2"),
            listOf("条目 2", "2", "150", "=B3*C3"),
            listOf("合计", "=SUM(B2:B3)", "", "=SUM(D2:D3)")
        )
    )
)

internal fun renderMarkdownToWordHtml(markdown: String): String {
    val lines = markdown.lines()
    val sb = StringBuilder()
    var inList = false
    var inCode = false
    var i = 0

    fun closeList() {
        if (inList) {
            sb.append("</ul>")
            inList = false
        }
    }

    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()
        if (trimmed.startsWith("```")) {
            closeList()
            if (!inCode) {
                sb.append("<pre><code>")
                inCode = true
            } else {
                sb.append("</code></pre>")
                inCode = false
            }
            i++
            continue
        }
        if (inCode) {
            sb.append(escapeXml(raw)).append("\n")
            i++
            continue
        }
        if (trimmed.isEmpty()) {
            closeList()
            i++
            continue
        }
        if (i + 1 < lines.size && trimmed.contains("|") && TABLE_SEPARATOR_REGEX.matches(lines[i + 1].trim())) {
            closeList()
            val header = splitMarkdownRow(trimmed)
            sb.append("<table><thead><tr>")
            header.forEach { cell -> sb.append("<th>").append(formatInlineHtml(cell)).append("</th>") }
            sb.append("</tr></thead><tbody>")
            i += 2
            while (i < lines.size) {
                val r = lines[i].trim()
                if (!r.contains("|") || r.isBlank()) break
                val cells = splitMarkdownRow(r)
                sb.append("<tr>")
                cells.forEach { cell ->
                    sb.append("<td contenteditable=\"true\">").append(formatInlineHtml(cell)).append("</td>")
                }
                sb.append("</tr>")
                i++
            }
            sb.append("</tbody></table>")
            continue
        }
        when {
            trimmed.startsWith("### ") -> {
                closeList()
                sb.append("<h3 contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(4))).append("</h3>")
            }
            trimmed.startsWith("## ") -> {
                closeList()
                sb.append("<h3 contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(3))).append("</h3>")
            }
            trimmed.startsWith("# ") -> {
                closeList()
                sb.append("<h2 contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(2))).append("</h2>")
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                if (!inList) {
                    sb.append("<ul>")
                    inList = true
                }
                sb.append("<li contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(2))).append("</li>")
            }
            else -> {
                closeList()
                sb.append("<p contenteditable=\"true\">").append(formatInlineHtml(trimmed)).append("</p>")
            }
        }
        i++
    }
    closeList()
    if (inCode) sb.append("</code></pre>")
    return sb.toString()
}

private fun formatInlineHtml(text: String): String {
    var s = escapeXml(text)
    s = s.replace(Regex("\\*\\*(.+?)\\*\\*"), "<strong>$1</strong>")
    s = s.replace(Regex("`([^`]+)`"), "<code>$1</code>")
    return s
}

internal fun buildExcelSpreadsheetXml(sheet: OfficeSheetData): String {
    val rowsXml = buildString {
        for (row in sheet.rows) {
            append("<Row>")
            for (cell in row) {
                val trimmed = cell.trim()
                val num = trimmed.toDoubleOrNull()
                if (num != null && trimmed.isNotEmpty()) {
                    append("<Cell><Data ss:Type=\"Number\">").append(escapeXml(trimmed)).append("</Data></Cell>")
                } else {
                    append("<Cell><Data ss:Type=\"String\">").append(escapeXml(trimmed)).append("</Data></Cell>")
                }
            }
            append("</Row>\n")
        }
    }
    val safeName = escapeXml(sheet.name.take(31).ifBlank { "Sheet1" })
    return """<?xml version="1.0" encoding="UTF-8"?>
<Workbook xmlns="urn:schemas-microsoft-com:office:spreadsheet" xmlns:ss="urn:schemas-microsoft-com:office:spreadsheet">
  <Worksheet ss:Name="$safeName">
    <Table>
$rowsXml    </Table>
  </Worksheet>
</Workbook>"""
}

internal fun buildCsvContent(sheet: OfficeSheetData): String {
    val body = sheet.rows.joinToString("\n") { row ->
        row.joinToString(",") { cell ->
            if (cell.contains(',') || cell.contains('"') || cell.contains('\n')) {
                "\"${cell.replace("\"", "\"\"")}\""
            } else {
                cell
            }
        }
    }
    return "\uFEFF$body"
}

internal fun buildWordCompatibleHtml(title: String, bodyHtml: String): String = """<!DOCTYPE html>
<html xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:w="urn:schemas-microsoft-com:office:word">
<head>
<meta charset="utf-8">
<title>${escapeXml(title)}</title>
<style>
  body { font-family: "PingFang SC", "Microsoft YaHei", sans-serif; line-height: 1.65; color: #111827; }
  h2 { font-size: 18pt; margin-bottom: 10pt; }
  h3 { font-size: 13pt; margin-top: 14pt; margin-bottom: 6pt; }
  table { border-collapse: collapse; width: 100%; margin: 10pt 0; }
  th, td { border: 1px solid #D1D5DB; padding: 6pt 8pt; text-align: left; }
  th { background: #F3F4F6; }
</style>
</head>
<body>
$bodyHtml
</body>
</html>"""

internal fun escapeXml(input: String): String =
    input.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
