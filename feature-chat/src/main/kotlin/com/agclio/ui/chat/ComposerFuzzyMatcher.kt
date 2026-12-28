package com.agclio.ui.chat

/**
 * Result of fuzzy-matching a query against a candidate title and optional aliases.
 * [titleRanges] contains sorted, non-overlapping inclusive character ranges in the candidate title.
 */
internal data class ComposerFuzzyMatch(
    val score: Int,
    val titleRanges: List<IntRange> = emptyList(),
)

/**
 * Pure-Kotlin fuzzy matcher and scorer for slash commands and `@` mentions:
 * exact (1000) > prefix (800) > word-boundary/camelCase (650) > substring (500) >
 * ordered subsequence with boundary/contiguous/CJK bonuses (180..450).
 */
internal object ComposerFuzzyMatcher {
    private const val SCORE_EXACT = 1_000
    private const val SCORE_PREFIX = 800
    private const val SCORE_WORD_BOUNDARY = 650
    private const val SCORE_SUBSTRING = 500
    private const val SCORE_SUBSEQUENCE_BASE = 180
    private const val SCORE_SUBSEQUENCE_CAP = 450

    fun match(
        query: String,
        title: String,
        aliases: List<String> = emptyList(),
        penalty: Int = 0,
    ): ComposerFuzzyMatch? {
        val trimmed = query.trim().removePrefix("/").removePrefix("@").trim()
        if (trimmed.isEmpty()) return ComposerFuzzyMatch(score = (1 - penalty).coerceAtLeast(1))

        val terms = trimmed.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return ComposerFuzzyMatch(score = (1 - penalty).coerceAtLeast(1))

        val titleMatch = matchMultiTerms(terms, title)
        val bestAliasScore = aliases
            .asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { alias -> matchMultiTerms(terms, alias)?.score }
            .maxOrNull()

        return when {
            titleMatch != null && bestAliasScore != null -> {
                val chosen = maxOf(titleMatch.score, bestAliasScore - 20)
                ComposerFuzzyMatch(
                    score = (chosen - penalty).coerceAtLeast(1),
                    titleRanges = titleMatch.titleRanges,
                )
            }
            titleMatch != null -> ComposerFuzzyMatch(
                score = (titleMatch.score - penalty).coerceAtLeast(1),
                titleRanges = titleMatch.titleRanges,
            )
            bestAliasScore != null -> ComposerFuzzyMatch(
                score = (bestAliasScore - 20 - penalty).coerceAtLeast(1),
                titleRanges = emptyList(),
            )
            else -> null
        }
    }

    private fun matchMultiTerms(terms: List<String>, candidate: String): ComposerFuzzyMatch? {
        if (candidate.isBlank()) return null
        val collected = mutableListOf<IntRange>()
        var totalScore = 0
        for (term in terms) {
            val single = matchSingleTerm(term, candidate) ?: return null
            totalScore += single.score
            collected += single.titleRanges
        }
        val avgScore = totalScore / terms.size
        val lengthBonus = (24 - candidate.length).coerceIn(0, 24)
        return ComposerFuzzyMatch(
            score = avgScore + lengthBonus,
            titleRanges = mergeRanges(collected),
        )
    }

    private fun matchSingleTerm(term: String, candidate: String): ComposerFuzzyMatch? {
        val q = term.lowercase()
        val c = candidate.lowercase()
        val stripped = c.trimStart('/', '@')
        val leadingTrim = c.length - stripped.length

        if (c == q) {
            return ComposerFuzzyMatch(SCORE_EXACT, listOf(0 until candidate.length))
        }
        if (leadingTrim > 0 && stripped == q) {
            return ComposerFuzzyMatch(SCORE_EXACT - 5, listOf(leadingTrim until candidate.length))
        }
        if (c.startsWith(q)) {
            return ComposerFuzzyMatch(SCORE_PREFIX, listOf(0 until q.length))
        }
        if (leadingTrim > 0 && stripped.startsWith(q)) {
            return ComposerFuzzyMatch(SCORE_PREFIX - 5, listOf(leadingTrim until (leadingTrim + q.length)))
        }
        val boundaryRange = findBoundarySubstring(q, candidate, c)
        if (boundaryRange != null) {
            return ComposerFuzzyMatch(SCORE_WORD_BOUNDARY, listOf(boundaryRange))
        }
        val subIndex = c.indexOf(q)
        if (subIndex >= 0) {
            val positionPenalty = subIndex.coerceAtMost(40)
            return ComposerFuzzyMatch(
                score = SCORE_SUBSTRING - positionPenalty,
                titleRanges = listOf(subIndex until (subIndex + q.length)),
            )
        }
        return matchSubsequence(q, candidate, c)
    }

    private fun findBoundarySubstring(q: String, original: String, lower: String): IntRange? {
        var from = 0
        while (from < lower.length) {
            val idx = lower.indexOf(q, startIndex = from)
            if (idx < 0) return null
            if (isWordBoundary(original, idx)) return idx until (idx + q.length)
            from = idx + 1
        }
        return null
    }

    private fun matchSubsequence(q: String, original: String, lower: String): ComposerFuzzyMatch? {
        val indices = IntArray(q.length)
        var qi = 0
        var ci = 0
        while (qi < q.length && ci < lower.length) {
            if (lower[ci] == q[qi]) {
                indices[qi] = ci
                qi++
            }
            ci++
        }
        if (qi < q.length) return null

        var bonus = 0
        for (i in indices.indices) {
            val pos = indices[i]
            if (isWordBoundary(original, pos)) bonus += 35
            if (i > 0 && pos == indices[i - 1] + 1) bonus += 25
        }
        val span = (indices.last() - indices.first() + 1).coerceAtLeast(1)
        val gapPenalty = ((span - q.length) * 4).coerceAtMost(120)
        val score = (SCORE_SUBSEQUENCE_BASE + bonus - gapPenalty).coerceIn(100, SCORE_SUBSEQUENCE_CAP)
        return ComposerFuzzyMatch(score = score, titleRanges = indicesToRanges(indices))
    }

    private fun isWordBoundary(text: String, index: Int): Boolean {
        if (index <= 0) return true
        val cur = text[index]
        val prev = text[index - 1]
        if (prev in SEPARATOR_CHARS) return true
        if (cur.isUpperCase() && prev.isLowerCase()) return true
        if (isCjk(cur)) return true
        return false
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
    }

    private fun indicesToRanges(indices: IntArray): List<IntRange> {
        if (indices.isEmpty()) return emptyList()
        val out = mutableListOf<IntRange>()
        var start = indices[0]
        var end = indices[0]
        for (i in 1 until indices.size) {
            if (indices[i] == end + 1) {
                end = indices[i]
            } else {
                out += start..end
                start = indices[i]
                end = indices[i]
            }
        }
        out += start..end
        return out
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.filterNot { it.isEmpty() }.sortedBy { it.first }
        if (sorted.isEmpty()) return emptyList()
        val out = mutableListOf<IntRange>()
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= cur.last + 1) {
                cur = cur.first..maxOf(cur.last, next.last)
            } else {
                out += cur
                cur = next
            }
        }
        out += cur
        return out
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
    private const val SEPARATOR_CHARS = " /-_.:@·()[]"
}
