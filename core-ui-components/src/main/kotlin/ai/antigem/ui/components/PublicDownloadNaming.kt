package ai.antigem.ui.components

internal fun publicDownloadRelativePath(downloadsDirectory: String, export: Boolean): String =
    if (export) "$downloadsDirectory/Agclio/Exports" else downloadsDirectory

/** Keep Unicode names, but never accept a path, hidden entry, control character or unbounded basename. */
internal fun safePublicDownloadName(raw: String): String {
    val leaf = raw.substringAfterLast('/').substringAfterLast('\\').map {
        if (it.isISOControl() || it.category == CharCategory.FORMAT || it in ":*?\"<>|") '_' else it
    }.joinToString("").trim { it.isWhitespace() || it == '.' }.ifBlank { "download" }

    // Leave room for MediaStore's pending prefixes and collision suffixes on a 255-byte filesystem.
    val maxBytes = 180
    if (leaf.toByteArray().size <= maxBytes) return leaf
    val dot = leaf.lastIndexOf('.')
    val suffix = leaf.substring(dot.coerceAtLeast(0)).takeIf {
        dot > 0 && it.toByteArray().size <= 24
    }.orEmpty()
    val stem = leaf.dropLast(suffix.length)
    val budget = maxBytes - suffix.toByteArray().size
    val prefix = buildString {
        var index = 0
        var bytes = 0
        while (index < stem.length) {
            val count = Character.charCount(stem.codePointAt(index))
            val next = stem.substring(index, index + count)
            bytes += next.toByteArray().size
            if (bytes > budget) break
            append(next)
            index += count
        }
    }
    return prefix.trimEnd(' ', '.') + suffix
}
