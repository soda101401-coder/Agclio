package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class CodexHistorySnapshot(
    val response: JsonObject,
    val thread: JsonObject,
    val turns: List<JsonObject>,
)

internal enum class CodexHistoryReload(val transcriptApplied: Boolean, val catalogUpdated: Boolean) {
    NOT_APPLIED(false, false),
    TRANSCRIPT_ONLY(true, false),
    TRANSCRIPT_AND_CATALOG(true, true);

    fun shouldPublish(keepVisibleHistory: Boolean): Boolean = transcriptApplied || !keepVisibleHistory
}

/** Hold paged reads off the live transcript until every requested page succeeds. */
internal suspend fun readCodexHistorySnapshot(
    id: String,
    completedTurnOnly: Boolean,
    request: suspend (String, JsonObject) -> Result<JsonElement>,
): Result<CodexHistorySnapshot> {
    val response = request("thread/read", buildJsonObject { put("threadId", id) })
        .getOrElse { return Result.failure(it) }.obj()
        ?: return Result.failure(IllegalStateException("Codex 没有返回有效的会话记录。"))
    val thread = response.o("thread")?.takeIf { it.str("id") == id }
        ?: return Result.failure(IllegalStateException("Codex 返回的会话与请求不一致。"))
    val turns = mutableListOf<JsonObject>()
    var cursor: String? = null
    var pages = 0
    do {
        val page = request("thread/turns/list", buildJsonObject {
            put("threadId", id); put("limit", if (completedTurnOnly) 1 else 30)
            put("itemsView", "full"); put("sortDirection", "desc")
            cursor?.let { put("cursor", it) }
        }).getOrElse { return Result.failure(it) }.obj()
        val data = page.a("data")
            ?: return Result.failure(IllegalStateException("Codex 没有返回有效的历史分页。"))
        for (turn in data) {
            turns.add(turn.obj() ?: return Result.failure(IllegalStateException("Codex 返回了无效的历史轮次。")))
        }
        cursor = page.str("nextCursor")
    } while (!completedTurnOnly && cursor != null && ++pages < 4)
    return Result.success(CodexHistorySnapshot(response, thread, turns))
}
