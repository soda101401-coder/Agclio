package ai.antigem.data.remote.services

import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.*

/** Read-only native trajectory review, never a Git/workspace diff substitute. */
object AgyTrajectoryReview {
    data class ReviewStep(val isUserInput: Boolean, val prompt: String?, val touchedPaths: List<String>)
    data class Snapshot(
        val block: StructuredBlock.FileDiff,
        val unavailable: List<String>,
        val omitted: Int,
        val steps: List<ReviewStep>,
    )

    internal fun fromRust(cascadeId: String, receipt: JsonElement): Snapshot {
        val payload = receipt.jsonObject
        var remaining = 384 * 1024
        var omitted = checkNotNull(payload["omitted"]?.jsonPrimitive?.intOrNull)
        val entries = checkNotNull(payload["diffs"]?.jsonArray).mapNotNull { record ->
            val diff = record.jsonObject
            val entry = preview(diff.getValue("uri").jsonPrimitive.content,
                diff.getValue("originalContent").jsonPrimitive.content,
                diff.getValue("modifiedContent").jsonPrimitive.content)
            if (entry == null || entry.diffPreview.length > remaining) {
                omitted++
                null
            } else {
                remaining -= entry.diffPreview.length
                entry
            }
        }
        val steps = if (payload["turnMetadataAvailable"]?.jsonPrimitive?.booleanOrNull == true) {
            checkNotNull(payload["reviewSteps"]?.jsonArray).map { item ->
                val step = item.jsonObject
                ReviewStep(
                    step["isUserInput"]?.jsonPrimitive?.booleanOrNull == true,
                    step["prompt"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                    step["touchedPaths"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                )
            }
        } else emptyList()
        return Snapshot(StructuredBlock.FileDiff(id = "hub-review:$cascadeId",
            entries = entries, summary = "原生会话变更 · ${entries.size} 个文件"),
            checkNotNull(payload["unavailableUris"]?.jsonArray).map { it.jsonPrimitive.content }, omitted, steps)
    }

    // A single replacement hunk with common prefix/suffix removed; it is a
    // bounded before/after preview, not a minimal edit script or a patch to apply.
    private fun preview(uri: String, old: String, new: String): FileDiffEntry? {
        if (old == new || old.contains('\u0000') || new.contains('\u0000')) return null
        fun lines(value: String) = if (value.isEmpty()) emptyList() else value.removeSuffix("\n").split('\n')
        val a = lines(old)
        val b = lines(new)
        var prefix = 0
        while (prefix < minOf(a.size, b.size) && a[prefix] == b[prefix]) prefix++
        var suffix = 0
        while (suffix < minOf(a.size, b.size) - prefix &&
            a[a.lastIndex - suffix] == b[b.lastIndex - suffix]) suffix++
        if (prefix == a.size && prefix == b.size) {
            // Newline-only changes must remain visible, not be called a no-op.
            prefix = 0
            suffix = 0
        }
        val before = a.subList(prefix, a.size - suffix)
        val after = b.subList(prefix, b.size - suffix)
        val diff = buildString {
            append("@@ -").append(if (before.isEmpty()) prefix else prefix + 1).append(',').append(before.size)
            append(" +").append(if (after.isEmpty()) prefix else prefix + 1).append(',').append(after.size).append(" @@\n")
            before.forEachIndexed { index, line ->
                append('-').append(line).append('\n')
                if (prefix + index == a.lastIndex && !old.endsWith('\n')) append("\\ No newline at end of file\n")
            }
            after.forEachIndexed { index, line ->
                append('+').append(line).append('\n')
                if (prefix + index == b.lastIndex && !new.endsWith('\n')) append("\\ No newline at end of file\n")
            }
        }
        return FileDiffEntry(
            path = uri,
            changeType = "modify",
            addedLines = after.size,
            removedLines = before.size,
            diffPreview = diff,
        )
    }
}
