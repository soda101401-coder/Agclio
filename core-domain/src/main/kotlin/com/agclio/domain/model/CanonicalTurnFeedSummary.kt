package com.agclio.domain.model

import kotlinx.serialization.Serializable

/**
 * Rust-projected per-category tool operation count for a single assistant turn.
 * Matches `CanonicalOperationCount` in `native/local-bridge/src/session_runtime/store/feed_projection.rs`.
 */
@Serializable
data class CanonicalOperationCount(
    val category: String,
    val count: Int,
) {
    fun toOperationSummaryCount(): OperationSummaryCount? {
        val parsed = runCatching { ToolSemanticCategory.valueOf(category) }.getOrNull() ?: return null
        return OperationSummaryCount(category = parsed, count = count)
    }
}

/**
 * Rust-projected merged file diff entry for a single assistant turn.
 * Matches `CanonicalFileDiffEntry` in `native/local-bridge/src/session_runtime/store/feed_projection.rs`.
 */
@Serializable
data class CanonicalFileDiffEntry(
    val path: String,
    val changeType: String,
    val addedLines: Int? = null,
    val removedLines: Int? = null,
    val diffPreview: String = "",
    val oldPath: String? = null,
) {
    fun toFileDiffEntry(): FileDiffEntry = FileDiffEntry(
        path = path,
        changeType = changeType,
        addedLines = addedLines,
        removedLines = removedLines,
        diffPreview = diffPreview,
        oldPath = oldPath,
    )
}

/** Per-tool path and status only; the actual Diff remains in the turn summary. */
@Serializable
data class CanonicalToolFilePath(val path: String, val changeType: String)

@Serializable
data class CanonicalToolFileChange(
    val messageId: String,
    val toolId: String,
    val status: String,
    val entries: List<CanonicalToolFilePath>,
)

/**
 * Rust-projected per-turn feed execution summary & merged file diffs.
 * Matches `CanonicalTurnFeedSummary` in `native/local-bridge/src/session_runtime/store/feed_projection.rs`.
 */
@Serializable
data class CanonicalTurnFeedSummary(
    val turnAnchorMessageId: String? = null,
    val firstAssistantMessageId: String,
    val lastAssistantMessageId: String,
    val completedStepCount: Int = 0,
    val thinkingCount: Int = 0,
    val noticeCount: Int = 0,
    val failureCount: Int = 0,
    val isRunning: Boolean = false,
    val categoryCounts: List<CanonicalOperationCount> = emptyList(),
    val mergedFileDiffs: List<CanonicalFileDiffEntry> = emptyList(),
    val diffStatus: String? = null,
    /** Old remote implementations omitted this; current Rust empty results are authoritative. */
    val diffProjectionComplete: Boolean = false,
    val toolFileChanges: List<CanonicalToolFileChange>? = null,
)
