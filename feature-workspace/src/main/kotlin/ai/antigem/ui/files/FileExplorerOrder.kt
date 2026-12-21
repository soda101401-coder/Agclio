package ai.antigem.ui.files

import ai.antigem.data.files.ExplorerEntry
import ai.antigem.data.files.ExplorerSettings
import ai.antigem.data.files.FileKinds
import ai.antigem.data.files.SortBy

private val naturalOrder = Comparator<String> { x, y ->
    var i = 0
    var j = 0
    while (i < x.length && j < y.length) {
        val ci = x[i]
        val cj = y[j]
        // Compare numeric runs only within the same decimal block. Comparing across
        // blocks numerically but against letters lexically creates comparator cycles.
        if (ci.isDigit() && cj.isDigit() && (ci == cj || ci - ci.digitToInt() == cj - cj.digitToInt())) {
            var si = i; while (i < x.length && x[i].isDigit()) i++
            var sj = j; while (j < y.length && y[j].isDigit()) j++
            while (si < i && x[si] == '0') si++
            while (sj < j && y[sj] == '0') sj++
            val lengthOrder = (i - si) - (j - sj)
            if (lengthOrder != 0) return@Comparator lengthOrder
            while (si < i) {
                val c = x[si++] - y[sj++]
                if (c != 0) return@Comparator c
            }
        } else {
            if (ci != cj) return@Comparator ci - cj
            i++; j++
        }
    }
    (x.length - i) - (y.length - j)
}

private class ExplorerSortEntry(val file: ExplorerEntry, byType: Boolean) {
    val name = file.name.lowercase()
    val extension = if (byType) FileKinds.extOf(file.name) else ""
}

internal fun arrange(list: List<ExplorerEntry>, s: ExplorerSettings): List<ExplorerEntry> {
    val shown = ArrayList<ExplorerSortEntry>(list.size)
    for (file in list) {
        if (s.showHidden || !file.hidden) shown.add(ExplorerSortEntry(file, s.sortBy == SortBy.TYPE))
    }
    val byName = Comparator<ExplorerSortEntry> { a, b -> naturalOrder.compare(a.name, b.name) }
    val base = when (s.sortBy) {
        SortBy.NAME -> byName
        SortBy.DATE -> compareBy<ExplorerSortEntry> { it.file.modTime }.then(byName)
        SortBy.SIZE -> compareBy<ExplorerSortEntry> {
            if (it.file.isDir) it.file.childCount.toLong() else it.file.size
        }.then(byName)
        SortBy.TYPE -> compareBy<ExplorerSortEntry> { it.extension }.then(byName)
    }
    val ordered = if (s.descending) base.reversed() else base
    shown.sortWith(if (s.foldersFirst) compareByDescending<ExplorerSortEntry> { it.file.isDir }.then(ordered) else ordered)
    return shown.map { it.file }
}
