package com.agclio.ui.ide

import java.security.MessageDigest
import com.agclio.domain.util.toHexString

internal fun diffReviewHash(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(bytes)
    }
    return digest.digest().toHexString()
}

internal fun reviewCoordinates(lines: List<ParsedDiffLine>, first: Int, last: Int): String? {
    if (first !in lines.indices || last !in lines.indices) return null
    val span = lines.subList(minOf(first, last), maxOf(first, last) + 1)
    if (span.any { it.type == DiffLineType.HunkHeader || it.type == DiffLineType.Meta ||
            (it.oldLineNum == null && it.newLineNum == null) }) return null
    fun range(numbers: List<Int>): String? = when {
        numbers.isEmpty() -> null
        numbers.first() == numbers.last() -> numbers.first().toString()
        else -> "${numbers.first()}–${numbers.last()}"
    }
    val old = range(span.mapNotNull { it.oldLineNum })
    val new = range(span.mapNotNull { it.newLineNum })
    return listOfNotNull(old?.let { "-$it" }, new?.let { "+$it" }).joinToString(" / ")
}
