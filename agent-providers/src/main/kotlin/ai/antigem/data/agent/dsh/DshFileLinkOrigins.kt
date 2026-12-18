package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.JsonObject

data class DshFileLinkOrigin(val runtimeId: String, val directory: String?)

/** Only evidence observed on the live, local session/follow connection. Not a history index. */
internal class DshFileLinkOrigins(private val sessionDirectory: String?) {
    private data class LocalRun(val runtimeId: String, val connection: Any)
    private val prompts = mutableMapOf<String, LocalRun>()
    private val replies = mutableMapOf<Int, Pair<JsonObject, DshFileLinkOrigin>>()
    private val turnReplies = mutableMapOf<Int, Int>()
    private var cwd = sessionDirectory
    private var awaitingPrompt = false
    private var turn: LocalRun? = null
    private var turnStartSeq: Int? = null

    @Synchronized fun sent(requestId: String, runtimeId: String, connection: Any) {
        prompts[requestId] = LocalRun(runtimeId, connection)
    }

    @Synchronized fun rejected(requestId: String) {
        prompts.remove(requestId)
    }

    @Synchronized fun snapshot(records: Map<Int, JsonObject>, directory: String?) {
        replies.entries.removeAll { (seq, entry) -> records[seq] != entry.first }
        turnReplies.entries.removeAll { (_, replySeq) -> replySeq !in replies }
        cwd = directory ?: sessionDirectory
        awaitingPrompt = false
        turn = null
        turnStartSeq = null
    }

    @Synchronized fun observe(seq: Int, event: JsonObject, runtimeId: String?, connection: Any?) {
        val data = event["data"] as? JsonObject ?: event
        when (event.str("type")) {
            "working-directory/change" -> cwd = data.str("cwd")?.takeIf { it.startsWith("/") }
            "turn/start" -> {
                awaitingPrompt = runtimeId != null
                turn = null
                turnStartSeq = seq
            }
            "user/message" -> {
                val requestId = (data["source"] as? JsonObject)?.str("rpcId")
                val sentFrom = requestId?.let(prompts::remove)
                if (awaitingPrompt) {
                    if (sentFrom != null && sentFrom.runtimeId == runtimeId && sentFrom.connection === connection) turn = sentFrom
                    awaitingPrompt = false
                }
            }
            "step/start" -> awaitingPrompt = false
            "assistant/message" -> {
                awaitingPrompt = false
                turn?.takeIf { it.runtimeId == runtimeId && it.connection === connection }?.let {
                    replies[seq] = event to DshFileLinkOrigin(it.runtimeId, cwd)
                    turnStartSeq?.let { startSeq -> turnReplies[startSeq] = seq }
                }
            }
            "turn/end" -> {
                awaitingPrompt = false
                turn = null
                turnStartSeq = null
            }
        }
    }

    @Synchronized fun forMessage(messageId: String): DshFileLinkOrigin? = when {
        messageId.startsWith("dsh-a-") ->
            messageId.removePrefix("dsh-a-").toIntOrNull()?.let { replies[it]?.second }
        messageId.startsWith("dsh-turn-") ->
            messageId.removePrefix("dsh-turn-").toIntOrNull()?.let { anchorSeq ->
                turnReplies[anchorSeq]?.let { replies[it]?.second } ?: replies[anchorSeq]?.second
            }
        else -> null
    }
}
