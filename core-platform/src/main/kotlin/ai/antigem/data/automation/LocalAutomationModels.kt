package ai.antigem.data.automation

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.TimeZone
import java.util.UUID

enum class AutomationEngine(val id: String, val displayName: String) {
    CODEX("codex", "Codex"),
    CLAUDE("claude", "Claude Code"),
    OPENCODE("opencode", "OpenCode"),
    DSH("dsh", "DeepSeek DSH"),
    AGY("agy", "AGY"),
    ACP("acp", "ACP"),
    RETIRED_PASEO("paseo", "Paseo"), // decode-only legacy automation ledger entry
    INSPECTION("local-source-inspection", "Agclio");

    val retired: Boolean get() = this == RETIRED_PASEO
    val requiresTarget: Boolean get() = this == ACP
    val requiresNativeIdentity: Boolean get() = requiresTarget || this == AGY

    companion object {
        fun fromId(id: String?): AutomationEngine =
            entries.single { it.id == id }
    }
}

enum class AutomationScheduleType(val id: String) {
    INTERVAL("interval"),
    DAILY("daily"),
    ONCE("once");

    companion object {
        fun fromId(id: String?): AutomationScheduleType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: INTERVAL
    }
}

enum class AutomationRunStatus(val id: String) {
    SUCCESS("success"),
    REVIEW("review"),
    FAILED("failed"),
    TIMEOUT("timeout"),
    DEFERRED("deferred"),
    CANCELLED("cancelled"),
    UNKNOWN("unknown"),
    BLOCKED("blocked");

    companion object {
        fun fromId(id: String?): AutomationRunStatus? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class LocalAutomationTask(
    val id: String = UUID.randomUUID().toString(),
    val revision: Long = 0L,
    val binding: String = "",
    val manualPending: Boolean = false,
    val activeRun: String = "",
    val activeAt: Long = 0L,
    val name: String,
    val prompt: String,
    val engine: AutomationEngine = AutomationEngine.CODEX,
    val workingDir: String = "",
    val scheduleType: AutomationScheduleType = AutomationScheduleType.INTERVAL,
    val intervalMinutes: Int = 60,
    val dailyHour: Int = 9,
    val dailyMinute: Int = 0,
    val onceAtMs: Long = 0L,
    val enabled: Boolean = true,
    val requireWifi: Boolean = false,
    val requireCharging: Boolean = false,
    val notifyOnlyOnIssue: Boolean = false,
    val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    val nextRunAtMs: Long = 0L,
    val lastRunAtMs: Long = 0L,
    val lastStatus: AutomationRunStatus? = null,
    val consecutiveFailures: Int = 0,
    val pausedByCircuitBreaker: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val nativeTarget: String = "",
    val nativeIdentity: String = "",
    val deferredUntilMs: Long = 0L
) {
    fun dueAt(now:Long):Boolean = !engine.retired && activeRun.isEmpty() && deferredUntilMs <= now &&
        (manualPending || (enabled && nextRunAtMs in 1L..now))
    fun requiresReschedule(nowMs: Long): Boolean =
        !engine.retired && engine != AutomationEngine.INSPECTION && !enabled &&
            scheduleType == AutomationScheduleType.ONCE && onceAtMs <= nowMs

    fun rescheduleOnce(nowMs: Long, delayMinutes: Int): LocalAutomationTask {
        require(requiresReschedule(nowMs) && delayMinutes >= MIN_INTERVAL_MINUTES)
        return copy(enabled = true, intervalMinutes = delayMinutes, onceAtMs = nowMs + delayMinutes * 60_000L)
    }

    companion object {
        const val MIN_INTERVAL_MINUTES = 5
        const val DEFAULT_TIMEOUT_SECONDS = 480L
        const val MIN_TIMEOUT_SECONDS = 30L
        const val MAX_TIMEOUT_SECONDS = 480L
    }
}

data class LocalAutomationRun(
    val id: String = UUID.randomUUID().toString(),
    val taskId: String,
    val taskName: String,
    val engine: AutomationEngine,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val durationMs: Long,
    val status: AutomationRunStatus,
    val exitCode: Int,
    val summary: String,
    val manual: Boolean = false
)

/** Pure scheduling math: computes next trigger epoch millis in [timeZone], or 0L if disabled/expired. */
fun computeNextRunAtMs(
    task: LocalAutomationTask,
    nowMs: Long,
    timeZone: TimeZone = TimeZone.getDefault()
): Long {
    if (!task.enabled) return 0L
    return when (task.scheduleType) {
        AutomationScheduleType.INTERVAL -> {
            val mins = task.intervalMinutes.coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES)
            nowMs + mins * 60_000L
        }
        AutomationScheduleType.DAILY -> {
            val zone = timeZone.toZoneId()
            val localDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val hour = task.dailyHour.coerceIn(0, 23)
            val minute = task.dailyMinute.coerceIn(0, 59)
            // Resolve each date separately; a DST gap must not shift the following day.
            fun dueAt(daysAhead: Long): Long = localDate.plusDays(daysAhead).atTime(hour, minute)
                .atZone(zone).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
            val today = dueAt(0)
            if (today > nowMs) today else dueAt(1)
        }
        AutomationScheduleType.ONCE -> {
            if (task.onceAtMs > nowMs) task.onceAtMs else 0L
        }
    }
}

/**
 * Applies a run result to [task], handling circuit-breaker auto-pause, deferral, and next-run math.
 * Returns `(updatedTask, trippedCircuitBreaker)`.
 */
fun applyRunOutcome(
    task: LocalAutomationTask,
    status: AutomationRunStatus,
    nowMs: Long,
    manual: Boolean = false,
    timeZone: TimeZone = TimeZone.getDefault(),
    maxConsecutiveFailures: Int = 3,
    deferMinutes: Int = 15
): Pair<LocalAutomationTask, Boolean> {
    if (status == AutomationRunStatus.DEFERRED) {
        val retryAt = nowMs + deferMinutes.coerceAtLeast(5) * 60_000L
        return task.copy(
            lastRunAtMs = nowMs,
            lastStatus = status,
            manualPending = manual, deferredUntilMs = retryAt
        ) to false
    }

    if (manual && status in setOf(AutomationRunStatus.SUCCESS, AutomationRunStatus.REVIEW, AutomationRunStatus.FAILED, AutomationRunStatus.TIMEOUT)) {
        return task.copy(lastRunAtMs = nowMs, lastStatus = status) to false
    }
    if (status == AutomationRunStatus.SUCCESS || status == AutomationRunStatus.REVIEW) {
        val stillEnabled = task.enabled && task.scheduleType != AutomationScheduleType.ONCE
        val base = task.copy(
            enabled = stillEnabled,
            lastRunAtMs = nowMs,
            lastStatus = status,
            consecutiveFailures = 0,
            pausedByCircuitBreaker = false
        )
        val nextAt = computeNextRunAtMs(base, nowMs, timeZone)
        return base.copy(nextRunAtMs = nextAt) to false
    }

    if (status == AutomationRunStatus.BLOCKED || status == AutomationRunStatus.UNKNOWN ||
        status == AutomationRunStatus.CANCELLED) {
        return task.copy(enabled = false, nextRunAtMs = 0L, lastRunAtMs = nowMs, lastStatus = status) to false
    }

    // FAILED or TIMEOUT
    val failures = task.consecutiveFailures + 1
    val tripped = failures >= maxConsecutiveFailures
    val stillEnabled = when {
        tripped -> false
        task.scheduleType == AutomationScheduleType.ONCE -> false
        else -> task.enabled
    }
    val base = task.copy(
        enabled = stillEnabled,
        lastRunAtMs = nowMs,
        lastStatus = status,
        consecutiveFailures = failures,
        pausedByCircuitBreaker = tripped
    )
    val nextAt = when {
        !stillEnabled -> 0L
        else -> computeNextRunAtMs(base, nowMs, timeZone)
    }
    return base.copy(nextRunAtMs = nextAt) to tripped
}


/** Single main-process owner. Never split a claim and its schedule across files. */
internal data class AutomationLedger(
    val tasks: List<LocalAutomationTask> = emptyList(),
    val runs: List<LocalAutomationRun> = emptyList()
) {
    fun replace(task: LocalAutomationTask) =
        copy(tasks = tasks.map { if (it.id == task.id) task else it })

    fun claim(expected: LocalAutomationTask, now: Long, runId: String): AutomationLedger {
        val task = tasks.singleOrNull { it.id == expected.id } ?: return this
        if (task != expected || task.activeRun.isNotEmpty()) return this
        if (!task.dueAt(now)) return this
        return replace(task.copy(
            activeRun = runId, activeAt = now, manualPending = false, deferredUntilMs = 0L
        ))
    }

    fun finish(run: LocalAutomationRun): AutomationLedger {
        val task = tasks.singleOrNull { it.id == run.taskId && it.activeRun == run.id } ?: return this
        val (updated, _) = applyRunOutcome(task, run.status, run.finishedAtMs, run.manual)
        return replace(updated.copy(activeRun = "", activeAt = 0L))
            .copy(runs = (listOf(run) + runs).take(LocalAutomationStore.MAX_RUN_HISTORY))
    }

    fun recover(now: Long): AutomationLedger = tasks.filter { it.activeRun.isNotBlank() }
        .fold(this) { state, task ->
            state.finish(LocalAutomationRun(
                task.activeRun, task.id, task.name, task.engine, task.activeAt, now,
                (now - task.activeAt).coerceAtLeast(0), AutomationRunStatus.UNKNOWN, -1, ""
            ))
        }
}

internal class LocalAutomationStore(private val baseDir: File) {
    private val file = File(baseDir, "automations.json")

    fun load(): AutomationLedger {
        if (java.nio.file.Files.notExists(file.toPath())) return AutomationLedger()
        val root = JSONObject(file.readText())
        require(root.getInt("version") == SCHEMA_VERSION)
        val tasks = root.getJSONArray("tasks")
        val runs = root.getJSONArray("runs")
        return AutomationLedger(
            List(tasks.length()) { taskFromJson(tasks.getJSONObject(it)) },
            List(runs.length()) { runFromJson(runs.getJSONObject(it)) }
        ).also { require(it.tasks.distinctBy { t -> t.id }.size == it.tasks.size) }
    }

    fun save(state: AutomationLedger) {
        baseDir.mkdirs()
        val root = JSONObject().put("version", SCHEMA_VERSION)
            .put("tasks", JSONArray().apply { state.tasks.forEach { put(taskToJson(it)) } })
            .put("runs", JSONArray().apply { state.runs.forEach { put(runToJson(it)) } })
        val tmp = File(baseDir, "automations.json.tmp")
        FileOutputStream(tmp).use { it.write(root.toString().toByteArray()); it.fd.sync() }
        java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    private fun taskToJson(t: LocalAutomationTask): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("revision", t.revision)
        put("binding", t.binding)
        put("manualPending", t.manualPending)
        put("activeRun", t.activeRun)
        put("activeAt", t.activeAt)
        put("name", t.name)
        put("prompt", t.prompt)
        put("engine", t.engine.id)
        put("workingDir", t.workingDir)
        put("scheduleType", t.scheduleType.id)
        put("intervalMinutes", t.intervalMinutes)
        put("dailyHour", t.dailyHour)
        put("dailyMinute", t.dailyMinute)
        put("onceAtMs", t.onceAtMs)
        put("enabled", t.enabled)
        put("requireWifi", t.requireWifi)
        put("requireCharging", t.requireCharging)
        put("notifyOnlyOnIssue", t.notifyOnlyOnIssue)
        put("timeoutSeconds", t.timeoutSeconds)
        put("nextRunAtMs", t.nextRunAtMs)
        put("lastRunAtMs", t.lastRunAtMs)
        put("lastStatus", t.lastStatus?.id ?: JSONObject.NULL)
        put("consecutiveFailures", t.consecutiveFailures)
        put("pausedByCircuitBreaker", t.pausedByCircuitBreaker)
        put("createdAtMs", t.createdAtMs)
        put("nativeTarget", t.nativeTarget)
        put("nativeIdentity", t.nativeIdentity)
        put("deferredUntilMs", t.deferredUntilMs)
    }

    private fun taskFromJson(o: JSONObject): LocalAutomationTask = LocalAutomationTask(
        id = o.getString("id").also { require(it.isNotBlank()) },
        revision = o.getLong("revision"),
        binding = o.getString("binding"),
        manualPending = o.getBoolean("manualPending"),
        activeRun = o.getString("activeRun"),
        activeAt = o.getLong("activeAt"),
        name = o.optString("name"),
        prompt = o.optString("prompt"),
        engine = AutomationEngine.entries.single { it.id == o.getString("engine") },
        workingDir = o.optString("workingDir"),
        scheduleType = AutomationScheduleType.entries.single { it.id == o.getString("scheduleType") },
        intervalMinutes = o.optInt("intervalMinutes", 60).coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES),
        dailyHour = o.optInt("dailyHour", 9).coerceIn(0, 23),
        dailyMinute = o.optInt("dailyMinute", 0).coerceIn(0, 59),
        onceAtMs = o.optLong("onceAtMs", 0L),
        enabled = o.getBoolean("enabled"),
        requireWifi = o.optBoolean("requireWifi", false),
        requireCharging = o.optBoolean("requireCharging", false),
        notifyOnlyOnIssue = o.optBoolean("notifyOnlyOnIssue", false),
        timeoutSeconds = o.optLong("timeoutSeconds", LocalAutomationTask.DEFAULT_TIMEOUT_SECONDS)
            .coerceIn(LocalAutomationTask.MIN_TIMEOUT_SECONDS, LocalAutomationTask.MAX_TIMEOUT_SECONDS),
        nextRunAtMs = o.optLong("nextRunAtMs", 0L),
        lastRunAtMs = o.optLong("lastRunAtMs", 0L),
        lastStatus = if (o.isNull("lastStatus")) null else AutomationRunStatus.fromId(o.optString("lastStatus")),
        consecutiveFailures = o.optInt("consecutiveFailures", 0).coerceAtLeast(0),
        pausedByCircuitBreaker = o.optBoolean("pausedByCircuitBreaker", false),
        createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis()),
        nativeTarget = o.optString("nativeTarget"),
        nativeIdentity = o.optString("nativeIdentity"),
        deferredUntilMs = o.optLong("deferredUntilMs",0L)
    ).let { task ->
        if (task.engine.retired) task.copy(enabled = false, manualPending = false, nextRunAtMs = 0L) else task
    }

    private fun runToJson(r: LocalAutomationRun): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("taskId", r.taskId)
        put("taskName", r.taskName)
        put("engine", r.engine.id)
        put("startedAtMs", r.startedAtMs)
        put("finishedAtMs", r.finishedAtMs)
        put("durationMs", r.durationMs)
        put("status", r.status.id)
        put("exitCode", r.exitCode)
        put("summary", r.summary.take(MAX_SUMMARY_CHARS))
        put("manual", r.manual)
    }

    private fun runFromJson(o: JSONObject): LocalAutomationRun = LocalAutomationRun(
        id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
        taskId = o.optString("taskId"),
        taskName = o.optString("taskName"),
        engine = AutomationEngine.fromId(o.optString("engine")),
        startedAtMs = o.optLong("startedAtMs", 0L),
        finishedAtMs = o.optLong("finishedAtMs", 0L),
        durationMs = o.optLong("durationMs", 0L),
        status = AutomationRunStatus.fromId(o.optString("status")) ?: AutomationRunStatus.FAILED,
        exitCode = o.optInt("exitCode", -1),
        summary = o.optString("summary"),
        manual = o.optBoolean("manual", false)
    )

    companion object {
        const val SCHEMA_VERSION = 2
        const val MAX_RUN_HISTORY = 100
        const val MAX_SUMMARY_CHARS = 1200
    }
}
