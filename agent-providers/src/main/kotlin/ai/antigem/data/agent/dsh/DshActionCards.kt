package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.dsh.DshTranscript.Companion.ACTION_CARD_OPEN_REGEX
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

internal fun DshTranscript.activeActionCardsImpl(): List<DshActionCard> =
    actionCardProposals.values.mapNotNull { card ->
        val phase = actionCardDecisions[card.cardId] ?: card.phase
        val merged = card.copy(phase = phase)
        merged.takeUnless { it.isSettled }
    }

internal fun DshTranscript.applyActionCardsProjection(obj: JsonObject?) {
    actionCardProposals.clear()
    actionCardDecisions.clear()
    invalidateDurableProjection()
    if (obj == null) return
    (obj["decisions"] as? JsonObject)?.entries?.forEach { (cardId, el) ->
        val phase = (el as? JsonObject)?.str("phase")
        if (!phase.isNullOrBlank()) actionCardDecisions[cardId] = phase
    }
    (obj["proposals"] as? JsonObject)?.entries?.forEach { (cardId, el) ->
        val pObj = el as? JsonObject ?: return@forEach
        val action = pObj.str("action")?.takeIf { it.isNotBlank() } ?: return@forEach
        val title = pObj.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
        val brief = pObj.str("brief")?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
        actionCardProposals[cardId] = DshActionCard(
            cardId = pObj.str("cardId")?.takeIf { it.isNotBlank() } ?: cardId,
            turn = pObj.int("turn") ?: 0,
            action = action,
            title = title,
            brief = brief,
            details = (pObj["details"] as? JsonObject) ?: buildJsonObject {},
            phase = actionCardDecisions[cardId]
        )
    }
}

/**
 * Strips ```` ```action-card ```` / `~~~action-card` fenced blocks from assistant text
 * (mirroring official `ui-action-cards`) and returns the first valid parsed proposal if any.
 */
internal fun DshTranscript.stripActionCardFences(text: String, cardId: String, turn: Int): Pair<String, DshActionCard?> {
    if (!text.contains("action-card", ignoreCase = true)) return text to null
    val keptLines = ArrayList<String>()
    var inActionFence = false
    var fenceChar = '`'
    var fenceLen = 3
    val fenceBuf = StringBuilder()
    var parsedCard: DshActionCard? = null

    for (line in text.lines()) {
        if (!inActionFence) {
            val m = ACTION_CARD_OPEN_REGEX.matchEntire(line)
            if (m != null) {
                inActionFence = true
                val marker = m.groupValues[1]
                fenceChar = marker.first()
                fenceLen = marker.length
                fenceBuf.setLength(0)
            } else {
                keptLines += line
            }
        } else {
            val trimmed = line.trimStart()
            val closes = trimmed.length >= fenceLen &&
                trimmed.takeWhile { it == fenceChar }.length >= fenceLen &&
                trimmed.dropWhile { it == fenceChar }.isBlank()
            if (closes) {
                inActionFence = false
                if (parsedCard == null) {
                    parsedCard = parseActionCardJson(fenceBuf.toString(), cardId, turn)
                }
            } else {
                if (fenceBuf.isNotEmpty()) fenceBuf.append('\n')
                fenceBuf.append(line)
            }
        }
    }
    return keptLines.joinToString("\n").trimEnd() to parsedCard
}

private fun DshTranscript.parseActionCardJson(raw: String, cardId: String, turn: Int): DshActionCard? {
    val obj = runCatching { DshProtocol.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
    val action = obj.str("action")?.takeIf { it.isNotBlank() } ?: return null
    val title = obj.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val brief = obj.str("brief")?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val details = (obj["details"] as? JsonObject) ?: buildJsonObject {}
    return DshActionCard(
        cardId = cardId,
        turn = turn,
        action = action,
        title = title,
        brief = brief,
        details = details,
        phase = actionCardDecisions[cardId]
    )
}
