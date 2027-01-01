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

        val diff = StringBuilder(header).append("Diff (old>new; use new ids only):")
        fun result(): String {
            val fullLength = header.length + rows.entries.sumOf { it.key.length + it.value.length + 4 }
            return if (diff.length < fullLength) diff.toString() else full()
        }

        // A fresh traversal with identical ordered fingerprints needs only an ID remap.
        // Comparing in order preserves FIFO pairing even for duplicate rows.
        if (fingerprints.size == previous.fingerprints.size) {
            val before = previous.fingerprints.values.iterator()
            if (fingerprints.values.all { it == before.next() }) {
                val ids = previous.fingerprints.keys.iterator()
                for (id in fingerprints.keys) diff.append(' ').append(ids.next()).append('>').append(id)
                diff.append('\n')
                return result()
            }
        }

        // Never reuse an e-id. Pair unchanged rows with their new ids, including duplicates.
        val old = mutableMapOf<String, ArrayDeque<String>>()
        previous.fingerprints.forEach { (id, fp) -> old.getOrPut(fp) { ArrayDeque() }.addLast(id) }
        val added = mutableListOf<String>()
        for ((id, fp) in fingerprints) {
            val was = old[fp]?.removeFirstOrNull()
            if (was == null) added.add(id) else diff.append(' ').append(was).append('>').append(id)
        }
        val union = previous.fingerprints.size + added.size
        val matched = fingerprints.size - added.size
        if (1.0 - matched.toDouble() / union > CHURN_THRESHOLD) return full()
        diff.append('\n')
        for (ids in old.values) for (id in ids) diff.append("- [$id]\n")
        for (id in added) diff.append("+ [$id] ").append(rows.getValue(id)).append('\n')
        return result()
    }
}
