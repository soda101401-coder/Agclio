package ai.antigem.ui.ide

sealed class DiffLineType {
    object HunkHeader : DiffLineType()
    object Addition : DiffLineType()
    object Deletion : DiffLineType()
    object Context : DiffLineType()
    object Meta : DiffLineType()
}

data class ParsedDiffLine(
    val type: DiffLineType,
    val text: String,
    val oldLineNum: Int? = null,
    val newLineNum: Int? = null
)

private val unifiedHunkHeader = Regex("""^@@\s+-(\d+)(?:,(\d+))?\s+\+(\d+)(?:,(\d+))?\s+@@(.*)""")

private class HunkRange(var next: Int, var remaining: Int) {
    fun take(): Int {
        remaining--
        return next++
    }
}

internal fun parseUnifiedDiff(diffText: String): List<ParsedDiffLine> {
    if (diffText.isBlank()) return emptyList()

    // Strip exactly the implicit final record, not a real blank context line.
    val records = diffText.removeSuffix("\n").split('\n')
    val crlf = records.first().endsWith('\r')
    val result = mutableListOf<ParsedDiffLine>()
    var old = HunkRange(0, 0)
    var new = HunkRange(0, 0)
    for (record in records) {
        val raw = if (crlf || record == "\r") record.removeSuffix("\r") else record
        if (raw.startsWith("diff --git ")) {
            old.remaining = 0
            new.remaining = 0
        }
        val header = unifiedHunkHeader.matchEntire(raw)
        if (header != null) {
            val oldRange = header.range(1, 2)
            val newRange = header.range(3, 4)
            old = oldRange ?: HunkRange(0, 0)
            new = newRange ?: HunkRange(0, 0)
            if (oldRange == null || newRange == null) {
                old.remaining = 0
                new.remaining = 0
            }
            result.add(ParsedDiffLine(DiffLineType.HunkHeader, raw))
            continue
        }
        if (raw.startsWith("\\")) continue // Git's no-newline marker consumes neither side.

        // Git can suppress the normal space prefix on an empty context line. Only
        // consume such a line while both declared hunk ranges still need a row.
        val line = when {
            raw.startsWith('+') && new.remaining > 0 ->
                ParsedDiffLine(DiffLineType.Addition, raw.substring(1), newLineNum = new.take())
            raw.startsWith('-') && old.remaining > 0 ->
                ParsedDiffLine(DiffLineType.Deletion, raw.substring(1), oldLineNum = old.take())
            (raw.isEmpty() || raw.startsWith(' ')) && old.remaining > 0 && new.remaining > 0 ->
                ParsedDiffLine(DiffLineType.Context, raw.removePrefix(" "), old.take(), new.take())
            raw.isEmpty() -> null // Transport/patch separator outside the hunk.
            else -> ParsedDiffLine(DiffLineType.Meta, raw)
        }
        if (line != null) result.add(line)
    }
    return result
}

private fun MatchResult.range(startGroup: Int, countGroup: Int): HunkRange? {
    val start = groupValues[startGroup].toIntOrNull() ?: return null
    val count = groupValues[countGroup].ifEmpty { "1" }.toIntOrNull() ?: return null
    if (count != 0 && (start == 0 || start.toLong() + count - 1 > Int.MAX_VALUE)) return null
    return HunkRange(start, count)
}
