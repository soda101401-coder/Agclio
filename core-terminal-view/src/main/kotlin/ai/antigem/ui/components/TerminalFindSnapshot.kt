package ai.antigem.ui.components

/** Immutable, bounded view of the active emulator. Physical rows preserve native scroll coordinates. */
internal class TerminalFindSnapshot private constructor(
    private val lines: List<Line>,
    val limited: Boolean,
) {
    private data class Line(val row: Int, val cellEnds: IntArray, val text: String) {
        val lastRow get() = row + cellEnds.lastIndex

        // Find the physical row holding the first character of this match, including wrapped output.
        fun rowAt(offset: Int): Int {
            var left = 0
            var right = cellEnds.lastIndex
            while (left < right) {
                val mid = (left + right) / 2
                if (cellEnds[mid] <= offset) left = mid + 1 else right = mid
            }
            return row + left
        }
    }
    data class Hit internal constructor(
        val row: Int, val snippet: String, val start: Int, val end: Int,
        internal val lineIndex: Int,
    )
    data class Results(val hits: List<Hit>, val limited: Boolean = false)

    fun find(query: String): Results {
        if (query.isBlank() || query.length > MAX_QUERY) return Results(emptyList())
        val hits = mutableListOf<Hit>()
        for (index in lines.indices.reversed()) {
            val line = lines[index]
            var next = line.text.indexOf(query, ignoreCase = true)
            while (next >= 0) {
                if (hits.size == MAX_HITS) return Results(hits, limited = true)
                val end = next + query.length
                val from = (next - 64).coerceAtLeast(0).let {
                    if (it > 0 && line.text[it].isLowSurrogate()) it - 1 else it
                }
                val until = (end + 96).coerceAtMost(line.text.length).let {
                    if (it < line.text.length && line.text[it].isLowSurrogate()) it + 1 else it
                }
                hits += Hit(line.rowAt(next), line.text.substring(from, until), next - from, end - from, index)
                next = line.text.indexOf(query, startIndex = end, ignoreCase = true)
            }
        }
        return Results(hits)
    }

    /** Text has shifted if the bounded row no longer contains the exact original logical line. */
    fun verifiedRow(hit: Hit, history: Int, rows: Int, read: (Int, Int) -> String): Int? {
        val line = lines.getOrNull(hit.lineIndex) ?: return null
        if (hit.row !in line.row..line.lastRow || line.row < -history || line.lastRow >= rows) return null
        return hit.row.takeIf { read(line.row, line.lastRow) == line.text }
    }

    companion object {
        const val MAX_ROWS = 1500
        const val MAX_HITS = 250
        const val MAX_QUERY = 128
        private const val MAX_CHARS = 256 * 1024

        /** Read newest first so a large transcript never cuts off the most recent output. */
        fun capture(history: Int, rows: Int, read: (Int) -> Pair<String, Boolean>): TerminalFindSnapshot {
            val physical = mutableListOf<Pair<String, Boolean>>()
            val first = maxOf(-history, rows - MAX_ROWS)
            var chars = 0
            for (row in rows - 1 downTo first) {
                val item = read(row)
                if (chars + item.first.length + 1 > MAX_CHARS) break
                physical += item
                chars += item.first.length + 1
            }
            val start = rows - physical.size
            val lines = mutableListOf<Line>()
            var logicalStart = start
            val text = StringBuilder()
            val cellEnds = mutableListOf<Int>()
            physical.asReversed().forEachIndexed { index, (value, wrapped) ->
                text.append(value)
                cellEnds += text.length
                val row = start + index
                if (!wrapped || row == rows - 1) {
                    if (text.isNotEmpty()) lines += Line(logicalStart, cellEnds.toIntArray(), text.toString())
                    logicalStart = row + 1
                    text.clear()
                    cellEnds.clear()
                }
            }
            return TerminalFindSnapshot(lines, start > -history)
        }
    }
}
