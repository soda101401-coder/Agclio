package ai.antigem.data.remote.services

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.StructuredBlock
import exa.language_server_pb.GetTrajectoryFileDiffsRequest
import exa.language_server_pb.TrajectoryFileDiff

/** Read-only native trajectory review, never a Git/workspace diff substitute. */
object AgyTrajectoryReview {
    data class Snapshot(val block: StructuredBlock.FileDiff, val unavailable: List<String>, val omitted: Int)

    suspend fun read(cascadeId: String, hubUrl: String = AuthPreferences.currentHubUrl): Result<Snapshot> {
        require(cascadeId.isNotBlank())
        val owner = LocalServerManager.agyHubPreviewStatus.value
        val account = AgyAccounts.executionGeneration
        return withAgyHubCascade(hubUrl, cascadeId) { client ->
            val response = client.GetTrajectoryFileDiffs().execute(
                GetTrajectoryFileDiffsRequest(conversation_id = cascadeId))
            val current = LocalServerManager.agyHubPreviewStatus.value
            check(account == AgyAccounts.executionGeneration &&
                owner.accountRevision == current.accountRevision && owner.generation == current.generation &&
                owner.hostGeneration == current.hostGeneration) { "Hub account or instance changed" }
            val candidates = response.diffs.filterNot { it.is_noop }
            val ambiguous = candidates.groupingBy { it.uri }.eachCount().filterValues { it > 1 }.keys
            var remaining = 384 * 1024
            var omitted = 0
            val entries = candidates.mapNotNull { file ->
                if (file.uri.isBlank() || file.uri in ambiguous || remaining <= 0 ||
                    file.original_content.length.toLong() + file.modified_content.length > minOf(64 * 1024, remaining)) {
                    omitted++
                    return@mapNotNull null
                }
                val entry = preview(file)
                if (entry == null) { omitted++; return@mapNotNull null }
                remaining -= entry.diffPreview.length
                if (remaining < 0) { omitted++; return@mapNotNull null }
                entry
            }
            Snapshot(StructuredBlock.FileDiff(id = "hub-review:$cascadeId",
                entries = entries, summary = "原生会话变更 · ${entries.size} 个文件"),
                response.unavailable_uris.distinct().take(100), omitted)
        }
    }

    // A single replacement hunk with common prefix/suffix removed; it is a
    // bounded before/after preview, not a minimal edit script or a patch to apply.
    internal fun preview(file: TrajectoryFileDiff): FileDiffEntry? {
        val old = file.original_content
        val new = file.modified_content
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
            path = file.uri,
            changeType = "modify",
            addedLines = after.size,
            removedLines = before.size,
            diffPreview = diff,
        )
    }
}
