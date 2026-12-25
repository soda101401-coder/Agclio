package ai.antigem.data.agent.dsh

// DSH JSONL v4 publishes the synced file with link(temp, final). EXDEV alone
// is ambiguous: don't classify tool, migration or unrelated filesystem failures.
private val publishError = Regex(
    """\bEXDEV\b[^\r\n]*?, link '([^'\r\n]*/session\.v4\.jsonl\.zstd)\.[0-9a-f]{12}\.tmp' -> '\1'"""
)

internal fun dshSessionSaveFailed(message: String): Boolean = publishError.containsMatchIn(message)

