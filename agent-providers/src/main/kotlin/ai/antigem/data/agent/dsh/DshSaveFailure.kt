package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.StructuredBlock

// DSH JSONL v4 publishes the synced file with link(temp, final). EXDEV alone
// is ambiguous: don't classify tool, migration or unrelated filesystem failures.
private val publishError = Regex(
    """\bEXDEV\b[^\r\n]*?, link '([^'\r\n]*/session\.v4\.jsonl\.zstd)\.[0-9a-f]{12}\.tmp' -> '\1'"""
)

private const val SAVE_TITLE = "DSH 会话保存失败"
private const val SAVE_MESSAGE = "当前环境无法写入会话文件（EXDEV）。本轮消息可能未保存，请先复制重要内容。"

internal fun dshSessionSaveFailed(message: String): Boolean = publishError.containsMatchIn(message)

internal fun dshSaveFailure(id: String, message: String, code: String? = null): StructuredBlock.ErrorDetail? {
    if (!dshSessionSaveFailed(message)) return null
    return StructuredBlock.ErrorDetail(
        id = id,
        title = SAVE_TITLE,
        userMessage = SAVE_MESSAGE,
        shortError = "EXDEV",
        fullError = if (code.isNullOrBlank()) message else "[$code] $message"
    )
}

internal fun dshDisplayError(message: String): String =
    if (dshSessionSaveFailed(message)) "$SAVE_TITLE：$SAVE_MESSAGE\n$message" else message

/** Keep the original diagnostic in the backend, not in a shareable message card. */
internal fun StructuredBlock.ErrorDetail.safeSaveCard() =
    copy(fullError = "EXDEV: cross-device link not permitted, link: session.v4.jsonl.zstd.*.tmp → session.v4.jsonl.zstd")
