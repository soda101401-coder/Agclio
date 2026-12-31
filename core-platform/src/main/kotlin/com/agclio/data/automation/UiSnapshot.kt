package com.agclio.data.automation

import java.security.MessageDigest
import java.util.UUID

/** Single-use comparison baseline: no previous screen text, raw filters or node handles. */
internal class UiSnapshot private constructor(
    val token: String,
    private val scope: String,
    private val fingerprints: Map<String, String>,
    private val truncated: Boolean,
    val includeBounds: Boolean,
    val foldLabels: Boolean,
) {
    companion object {
        private const val CHURN_THRESHOLD = 0.65

        private fun MessageDigest.hash(value: String): String =
            String(digest(value.toByteArray()), Charsets.ISO_8859_1)

        fun scope(window: Int, pkg: String, filter: String?, max: Int, bounds: Boolean): String =
            MessageDigest.getInstance("SHA-256").hash("$window:$pkg:$max:$bounds:" + filter.orEmpty())

        fun capture(
            scope: String,
            rows: Map<String, String>,
            truncated: Boolean,
            includeBounds: Boolean = false,
            foldLabels: Boolean = !includeBounds,
        ): UiSnapshot {
            val digest = MessageDigest.getInstance("SHA-256")
            return UiSnapshot(
                UUID.randomUUID().toString(),
                scope,
                rows.mapValues { digest.hash(it.value) },
                truncated,
                includeBounds,
                foldLabels,
            )
        }
    }

    fun accepts(since: String, expectedScope: String): Boolean =
        !truncated && token == since && scope == expectedScope

    fun hasId(id: String): Boolean = fingerprints.containsKey(id)

    fun matches(id: String, line: String): Boolean =
        fingerprints[id] == MessageDigest.getInstance("SHA-256").hash(line)

    fun render(rows: Map<String, String>, previous: UiSnapshot?, since: String): String {
        val header = "Snapshot $token\n"
        fun full() = buildString {
            append(header)
            rows.forEach { (id, line) -> append("[$id] $line\n") }
            if (rows.isEmpty()) append("No matching elements.\n")
            if (truncated) append("More elements omitted; use filter or max_elements.\n")
        }
        if (previous == null || previous.token != since || previous.scope != scope ||
            previous.truncated || truncated || rows.isEmpty()) return full()

        // Never reuse an e-id. Pair unchanged rows with their new ids, including duplicates.
        val old = mutableMapOf<String, ArrayDeque<String>>()
        previous.fingerprints.forEach { (id, fp) -> old.getOrPut(fp) { ArrayDeque() }.addLast(id) }
        val remap = mutableListOf<String>()
        val added = mutableListOf<String>()
        for ((id, fp) in fingerprints) {
            val was = old[fp]?.removeFirstOrNull()
            if (was == null) added.add(id) else remap.add("$was>$id")
        }
        val union = previous.fingerprints.size + added.size
        if (1.0 - remap.size.toDouble() / union > CHURN_THRESHOLD) return full()
        val diff = buildString {
            append(header)
            append("Diff (old>new; use new ids only): ").append(remap.joinToString(" ")).append('\n')
            for (ids in old.values) for (id in ids) append("- [$id]\n")
            for (id in added) append("+ [$id] ").append(rows.getValue(id)).append('\n')
        }
        return if (diff.length < header.length + rows.entries.sumOf { it.key.length + it.value.length + 4 }) diff else full()
    }
}
