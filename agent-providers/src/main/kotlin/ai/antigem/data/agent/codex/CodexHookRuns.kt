package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexTranscript.Item
import ai.antigem.data.agent.codex.CodexTranscript.Turn
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonObject

internal const val HOOK_RUN_ITEM = "__hookRun"

internal fun CodexTranscript.applyHookRun(params: JsonObject, started: Boolean): Boolean {
    val run = params.o("run") ?: return false
    val id = run.str("id")?.takeIf(String::isNotBlank) ?: return false
    val turnId = params.str("turnId")?.takeIf(String::isNotBlank)
    if (turnId == null) {
        if (started) activeHooks[id] = hookRunLabel(run) else activeHooks.remove(id)
        return true
    }

    val turn = turns.getOrPut(turnId) { Turn(turnId).apply { status = "unknown" } }
    val itemId = "hook:$id"
    val previous = turn.items[itemId]
    if (started && previous != null && !previous.streaming) return false
    val merged = if (previous == null) run else JsonObject(previous.json + run)
    if (previous != null && previous.json == merged && previous.streaming == started) return false
    val item = Item(itemId, HOOK_RUN_ITEM, merged).apply {
        streaming = started
        startedAt = previous?.startedAt ?: System.currentTimeMillis()
    }
    turn.items[itemId] = item
    turn.projectionVersion++
    return true
}

internal fun hookRunLabel(run: JsonObject): String =
    run.str("eventName")?.takeIf(String::isNotBlank)
        ?: run.str("statusMessage")?.takeIf(String::isNotBlank)?.take(64)
        ?: "Hook"

internal fun Item.hookToolCall(turnRunning: Boolean): ToolCall {
    val status = when (json.str("status")) {
        "completed" -> "SUCCESS"
        "failed" -> "FAILED"
        "blocked" -> "REJECTED"
        "stopped" -> "TERMINATED"
        "running", null -> if (streaming && turnRunning) "RUNNING" else "UNKNOWN"
        else -> "UNKNOWN"
    }
    val event = json.str("eventName")?.takeIf(String::isNotBlank)
    val result = buildList {
        json.str("statusMessage")?.takeIf(String::isNotBlank)?.let { add(it.take(4000)) }
        json.a("entries").orEmpty().take(32).forEach { entry ->
            val output = entry.obj()
            if (output.str("kind") in setOf("warning", "stop", "feedback", "error")) {
                output.str("text")?.takeIf(String::isNotBlank)?.let { add(it.take(4000)) }
            }
        }
    }.distinct().joinToString("\n")
    return ToolCall(
        id = CodexTranscript.safeId(id),
        name = "hook",
        toolType = ToolType.UNKNOWN,
        command = event.orEmpty(),
        actionTitle = listOfNotNull("Hook", event).joinToString(" · "),
        status = status,
        output = result,
        durationMs = json.long("durationMs")?.takeIf { it >= 0 },
        interactionType = "codex"
    )
}

/** The server history has turn items but can omit live hook notifications. */
internal fun restoreObservedHookRuns(snapshot: Turn, previous: Turn) {
    if (previous.items.values.none { it.type == HOOK_RUN_ITEM }) return
    val before = HashMap<String, List<Item>>()
    var pending = mutableListOf<Item>()
    previous.items.values.forEach { item ->
        if (item.type == HOOK_RUN_ITEM && item.id !in snapshot.items) {
            pending.add(item)
        } else if (item.id in snapshot.items && pending.isNotEmpty()) {
            before[item.id] = pending
            pending = mutableListOf()
        }
    }
    val ordered = LinkedHashMap<String, Item>()
    snapshot.items.forEach { (id, item) ->
        before[id].orEmpty().forEach { ordered[it.id] = it }
        ordered[id] = item
    }
    pending.forEach { ordered[it.id] = it }
    snapshot.items.clear()
    snapshot.items.putAll(ordered)
}
