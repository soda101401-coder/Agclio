package ai.antigem.data.agent.acp

import ai.antigem.data.local.AgyNativeFeedbackLease
import kotlinx.serialization.json.*

data class AgyNativeTaskRecord(
    val sessionId: String, val taskId: String, val stepIdx: Long,
    val toolId: String? = null, val status: String = "启动记录 · 当前状态未知",
    val observedAtMs: Long? = null, val action: String? = null, val diagnostic: String? = null
)
data class AgyNativeTaskSnapshot(val tasks: List<AgyNativeTaskRecord>, val truncated: Boolean, val observedAtMs: Long)
private fun taskStep(session: String, id: String): Long? =
    id.takeIf { it.startsWith("$session/task-") }?.removePrefix("$session/task-")
        ?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Pinned native transcript layout; never persist commands or outputs. */
internal fun projectAgyNativeTasks(root: String, rows: List<JsonObject>): List<AgyNativeTaskRecord> {
    val tasks = linkedMapOf<String, AgyNativeTaskRecord>()
    val prefix = Regex.escape(root)
    val finish = Regex("""^\[Message\] timestamp=\S+ sender=($prefix/task-\d+) priority=\S+ content=Task id "($prefix/task-\d+)" (finished with result:|was canceled with result:)$""")
    for (row in rows) {
        val text = row.string("content") ?: continue
        val at = row.string("created_at")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        if (row.string("source") == "MODEL" && row.string("type") == "GENERIC" && row.string("status") == "RUNNING") {
            val step = (row["step_index"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: continue
            val id = "$root/task-$step"
            val lines = text.lineSequence().take(4).toList()
            if (lines.firstOrNull()?.startsWith("Created At: ") != true ||
                lines.getOrNull(1) != "Tool is running as a background task with task id: $id" ||
                lines.getOrNull(2)?.startsWith("Task Description: ") != true ||
                lines.getOrNull(3)?.startsWith("Task logs are available at: ") != true) continue
            tasks.putIfAbsent(id, AgyNativeTaskRecord(root, id, step, observedAtMs = at))
        } else if (row.string("source") == "SYSTEM" && row.string("type") == "SYSTEM_MESSAGE") {
            val match = text.lineSequence().take(8).firstNotNullOfOrNull { finish.matchEntire(it) } ?: continue
            val id = match.groupValues[1]
            if (id != match.groupValues[2]) continue
            val step = taskStep(root, id) ?: continue
            tasks[id] = AgyNativeTaskRecord(root, id, step,
                status = if (match.groupValues[3].startsWith("was canceled")) "原生记录：已取消" else "原生记录：已结束（结果未采集）",
                observedAtMs = at)
        }
    }
    return tasks.values.toList().takeLast(128)
}
fun mergeAgyNativeTaskHooks(records: List<AgyNativeTaskRecord>,
    events: List<AgyNativeFeedbackLease.HookEvent>): List<AgyNativeTaskRecord> {
    val tasks = records.associateBy { it.taskId }.toMutableMap()
    for (event in events.sortedBy { it.sequence }) {
        if (event.event != "PostToolUse") continue
        val action = event.taskAction
        val id = if (event.toolName == "manage_task") event.taskId
            else if (event.toolName == "run_command") event.stepIdx?.let { event.nativeSessionId + "/task-" + it }
                ?.takeIf { it in tasks } else null
        if (id == null) continue
        val step = taskStep(event.nativeSessionId, id) ?: continue
        val old = tasks[id]
        if (old?.observedAtMs?.let { it > event.observedAtMs } == true) continue
        val status = when {
            event.toolName == "run_command" -> if (event.error == null) "原生命令结束" else "原生命令失败"
            action == "kill" && event.error == null -> "原生终止操作已返回"
            else -> old?.status ?: "原生任务操作记录 · 当前状态未知"
        }
        tasks[id] = AgyNativeTaskRecord(event.nativeSessionId, id, step, old?.toolId
            ?: event.toolId.takeIf { event.toolName == "run_command" }, status, event.observedAtMs, action, event.error)
    }
    return tasks.values.sortedByDescending { it.observedAtMs ?: 0L }.take(128)
}
