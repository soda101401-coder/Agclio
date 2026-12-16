package ai.antigem.data.automation

import ai.antigem.data.local.RustPublicServices
import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files

// Separate namespace from saved Agent drafts. No CLI, repository config or authentication is used.
const val LOCAL_REVIEW = "project-source-check-v1"

private fun InspectionDraftScope.identity() = key().joinToString("") { "%02x".format(it.toInt() and 255) }

fun LocalAutomationTask.matchesInspection(scope: InspectionDraftScope?): Boolean =
    scope != null && scope.agentId == LOCAL_REVIEW && engine == AutomationEngine.INSPECTION &&
        workingDir == scope.guestProjectRoot && binding == scope.identity() && prompt.isEmpty()

internal fun inspectionTask(
    scope: InspectionDraftScope, name: String, minutes: Int, previous: LocalAutomationTask?, now: Long
): LocalAutomationTask {
    require(scope.agentId == LOCAL_REVIEW && minutes in setOf(0, 60, 360, 1440))
    require(previous == null || previous.matchesInspection(scope) && previous.activeRun.isEmpty())
    val base = previous ?: LocalAutomationTask(
        binding = scope.identity(), name = name.take(96), prompt = "", engine = AutomationEngine.INSPECTION,
        workingDir = scope.guestProjectRoot, enabled = false, timeoutSeconds = 30,
        scheduleType = AutomationScheduleType.ONCE, notifyOnlyOnIssue = true
    )
    val updated = base.copy(revision = base.revision + 1)
    if (minutes == 0) return updated.copy(manualPending = true)
    val scheduled = updated.copy(
        scheduleType = AutomationScheduleType.INTERVAL, intervalMinutes = minutes,
        enabled = true, pausedByCircuitBreaker = false, consecutiveFailures = 0
    )
    return scheduled.copy(nextRunAtMs = computeNextRunAtMs(scheduled, now))
}

private const val MAX_FILE = 512 * 1024
private const val MAX_TOTAL = 24 * 1024 * 1024
private const val MAX_ENTRIES = 12000
private val ignored = setOf("build", "dist", "node_modules", "vendor", "target", "__pycache__", "out")
private val extensions = setOf(
    "kt", "kts", "java", "rs", "c", "cc", "cpp", "h", "hpp", "go", "swift", "py", "rb", "php",
    "js", "ts", "jsx", "tsx", "vue", "dart", "sh", "css", "html", "xml", "json", "toml", "yaml", "yml", "md"
)

internal class InspectionReport {
    var checked = 0
    var skipped = 0
    var conflicts = 0
    private var large = 0
    private val findings = mutableListOf<String>()
    var limited = false
    val needsReview get() = conflicts > 0 || large > 0 || skipped > 0 || limited || checked == 0

    fun inspect(relative: String, bytes: ByteArray) {
        if (bytes.size > MAX_FILE || 0.toByte() in bytes) {
            skipped++
            return
        }
        checked++
        var start = 0
        var split = false
        var lines = 0
        val label = relative.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.takeLast(110)
        bytes.toString(Charsets.UTF_8).lineSequence().forEach { line ->
            lines++
            when {
                line.startsWith("<<<<<<< ") -> { start = lines; split = false }
                start != 0 && line == "=======" -> split = true
                split && line.startsWith(">>>>>>> ") -> {
                    conflicts++
                    if (findings.size < 6) findings.add("⚠ $label:$start")
                    start = 0
                    split = false
                }
            }
        }
        if (bytes.lastOrNull() == 10.toByte() || bytes.lastOrNull() == 13.toByte()) lines--
        if (lines > 1000 && relative.substringAfterLast('.') !in setOf("md", "json", "xml", "yaml", "yml")) {
            large++
            if (findings.size < 6) findings.add(">1000 · $label")
        }
    }

    fun summary(zh: Boolean): String = buildString {
        if (zh) append("检查 $checked 个文件 · 疑似冲突 $conflicts 处 · 超千行源码 $large 个 · 跳过 $skipped 项")
        else append("Files checked: $checked · Possible conflicts: $conflicts · Over 1,000 lines: $large · Skipped: $skipped")
        if (limited) append(if (zh) "\n达到检查上限，仅显示部分结果。" else "\nScan limit reached. Partial results only.")
        if (checked == 0) append(if (zh) "\n没有检查到支持的文本文件。" else "\nNo supported text files checked.")
        findings.forEach { append('\n').append(it) }
    }
}

/** Each child is opened relative to a live descriptor, never by following a mutable parent path.
 * Only the bounded report survives. No shell, Git invocation, project scripts, or project text. */
private class SourceInspection {
    private val report = InspectionReport()
    private var remaining = MAX_TOTAL
    private var entries = MAX_ENTRIES

    suspend fun scan(root: File, scope: InspectionDraftScope): InspectionReport {
        directory(root, "", 0, scope.projectId)
        return report
    }

    private suspend fun directory(path: File, prefix: String, depth: Int, rootIdentity: String? = null) {
        val fd = Os.open(path.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
        try {
            val stat = Os.fstat(fd)
            require(OsConstants.S_ISDIR(stat.st_mode))
            if (rootIdentity != null) require("${stat.st_dev}:${stat.st_ino}" == rootIdentity)
            ParcelFileDescriptor.dup(fd).use { pin ->
                val directoryHandle = File("/proc/self/fd/${pin.fd}")
                Files.newDirectoryStream(directoryHandle.toPath()).use { stream ->
                    for (entry in stream) {
                        currentCoroutineContext().ensureActive()
                        if (--entries < 0 || remaining <= 0 || report.limited) {
                            report.limited = true
                            break
                        }
                        val name = entry.fileName.toString()
                        if (name.startsWith('.') || name in ignored) continue
                        val child = File(directoryHandle, name)
                        try {
                            val info = Os.lstat(child.path)
                            when {
                                OsConstants.S_ISDIR(info.st_mode) -> {
                                    if (depth < 24) directory(child, prefix + name + "/", depth + 1)
                                    else report.skipped++
                                }
                                !OsConstants.S_ISREG(info.st_mode) -> report.skipped++
                                name.substringAfterLast('.', "").lowercase() !in extensions -> continue
                                info.st_nlink != 1L || info.st_size > MAX_FILE -> report.skipped++
                                info.st_size > remaining -> report.limited = true
                                else -> {
                                    val file = Os.open(child.path,
                                        OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
                                    try {
                                        val actual = Os.fstat(file)
                                        require(OsConstants.S_ISREG(actual.st_mode) && actual.st_nlink == 1L &&
                                            actual.st_dev == info.st_dev && actual.st_ino == info.st_ino &&
                                            actual.st_size == info.st_size)
                                        val bytes = ByteArray(info.st_size.toInt())
                                        var used = 0
                                        while (used < bytes.size) {
                                            currentCoroutineContext().ensureActive()
                                            val read = Os.read(file, bytes, used, bytes.size - used)
                                            if (read <= 0) break
                                            used += read
                                        }
                                        remaining -= used
                                        if (used == bytes.size && Os.fstat(file).st_size == info.st_size)
                                            report.inspect(prefix + name, bytes)
                                        else report.skipped++
                                    } finally { Os.close(file) }
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            report.skipped++
                        }
                    }
                }
            }
        } finally { Os.close(fd) }
    }
}

internal data class InspectionOutcome(val status: AutomationRunStatus, val summary: String)

internal suspend fun inspectProject(app: Context, task: LocalAutomationTask): InspectionOutcome {
    return runInspection(task, app.resources.configuration.locales[0].language == "zh",
        current = { captureInspectionDraftScope(app, task.workingDir, LOCAL_REVIEW) },
        scan = { scope ->
            val root = File(RustPublicServices.projectPath(app, scope.guestProjectRoot, false))
            SourceInspection().scan(root, scope)
        })
}

internal suspend fun runInspection(
    task: LocalAutomationTask,
    zh: Boolean,
    current: () -> InspectionDraftScope?,
    scan: suspend (InspectionDraftScope) -> InspectionReport
): InspectionOutcome {
    val blocked = InspectionOutcome(AutomationRunStatus.BLOCKED,
        if (zh) "项目、配置或本机环境已变化，请重新选择项目。" else "The project, profile or environment changed. Select the project again.")
    return try {
        withTimeoutOrNull(30_000L) {
            val scope = current() ?: return@withTimeoutOrNull blocked
            if (!task.matchesInspection(scope)) return@withTimeoutOrNull blocked
            val report = scan(scope)
            currentCoroutineContext().ensureActive()
            if (scope != current()) return@withTimeoutOrNull blocked
            InspectionOutcome(
                if (report.needsReview) AutomationRunStatus.REVIEW else AutomationRunStatus.SUCCESS,
                report.summary(zh)
            )
        } ?: InspectionOutcome(AutomationRunStatus.TIMEOUT, if (zh) "本机检查超时。" else "Local check timed out.")
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        InspectionOutcome(AutomationRunStatus.FAILED, if (zh) "无法读取项目目录。" else "Could not read the project directory.")
    }
}
