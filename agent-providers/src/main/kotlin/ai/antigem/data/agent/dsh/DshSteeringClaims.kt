package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** DSH's next-step claim identifies an in-turn user message; a queue edit alone never does. */
internal class DshSteeringClaims {
    private val pending = mutableListOf<String?>()
    private val claimed = mutableSetOf<String>()
    private val supplements = mutableMapOf<Int, String>()

    fun restore(events: Map<Int, JsonObject>, nextStep: List<JsonObject>) {
        pending.clear()
        claimed.clear()
        supplements.clear()
        // DshTranscript's durable events are ordered by sequence, not arrival.
        for ((seq, event) in events) observe(seq, event)
        // Snapshot projections can include pending input older than the retained event slice.
        pending.clear()
        nextStep.mapTo(pending) { it.userId() }
    }

    private fun JsonObject.userId(): String? =
        str("id")?.takeIf { it.isNotBlank() && (get("source") as? JsonObject)?.str("kind") == "user" }

    fun observe(seq: Int, event: JsonObject) {
        val data = event["data"] as? JsonObject ?: event
        when (event.str("type")) {
            "user/message" -> {
                val id = data.userId() ?: return
                if (claimed.remove(id)) supplements[seq] = id
            }
            "agent/inbox/spliced" -> {
                val inserted = (data["inserted"] as? JsonArray).orEmpty().map { (it as? JsonObject)?.userId() }
                if (data.str("target") == "next-step") {
                    val start = (data["start"] as? JsonPrimitive)?.intOrNull ?: 0
                    val count = (data["removedCount"] as? JsonPrimitive)?.intOrNull ?: 0
                    if (start !in 0..pending.size || count !in 0..(pending.size - start)) {
                        pending.clear()
                        claimed.clear()
                        return
                    }
                    val removed = pending.subList(start, start + count)
                    if (count > 0 && data.str("outcome") != "canceled") {
                        claimed.clear()
                        removed.filterNotNullTo(claimed)
                    }
                    removed.clear()
                    pending.addAll(start, inserted)
                }
                // Returned claims and requeued messages no longer belong to the previous batch.
                inserted.forEach { if (it != null) claimed.remove(it) }
            }
        }
    }

    fun matches(seq: Int, data: JsonObject): Boolean = supplements[seq]?.let { it == data.userId() } == true
}
