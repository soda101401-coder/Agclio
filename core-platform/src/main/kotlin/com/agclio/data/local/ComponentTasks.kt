package com.agclio.data.local

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * App-owned component operations. The tool and Agent UI adapters retain their
 * existing result contracts, but share task ownership, cancellation and the
 * standalone component worker. Never depend on a guest or public Bridge.
 */
object ComponentTasks {
    internal val lock = Any()
    internal fun cliTaskId(runtimeId: String, toolId: String): String = "cli:$runtimeId:$toolId"
    // DSH's visible install progress is a single slot; preserve its existing serialization.
    internal const val DSH_INSTALL_TASK_GROUP = "dsh-install"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Task(val job: Job, val group: String?)
    private val tasks = mutableMapOf<String, Task>()
    private val _busy = MutableStateFlow(false)
    internal val busy = _busy.asStateFlow()

    fun start(
        id: String,
        exclusiveGroup: String? = null,
        onStart: () -> Unit,
        onComplete: (Throwable?) -> Unit,
        operation: suspend () -> Unit
    ): Boolean = synchronized(lock) {
        // The app exit admission check uses the same task lock: no late
        // component install can enter between an idle observation and Exit.
        if (LocalServerManager.appExitInProgress || id in tasks ||
            (exclusiveGroup != null && tasks.values.any { it.group == exclusiveGroup })) {
            return@synchronized false
        }
        onStart()
        // Completion is reported to the existing task projection. A failing
        // component operation must not become an uncaught Android exception.
        val job = scope.async(start = CoroutineStart.LAZY) { operation() }
        tasks[id] = Task(job, exclusiveGroup)
        _busy.value = true
        job.invokeOnCompletion { failure ->
            synchronized(lock) {
                if (tasks[id]?.job === job) {
                    tasks.remove(id)
                    _busy.value = tasks.isNotEmpty()
                    onComplete(failure)
                }
            }
        }
        job.start()
        true
    }

    /** The caller only awaits the result; canceling its observation does not cancel the operation. */
    suspend fun <T> awaitOwned(id: String, busyMessage: String, operation: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        var completed: Result<T>? = null
        check(start(id, onStart = {}, onComplete = { failure ->
            if (failure != null) result.completeExceptionally(failure)
            else result.complete(checkNotNull(completed).getOrThrow())
        }) {
            completed = Result.success(operation())
        }) { busyMessage }
        return result.await()
    }

    fun cancel(id: String): Boolean = synchronized(lock) {
        val task = tasks[id] ?: return@synchronized false
        task.job.cancel()
        true
    }

    internal class CommandFailed(val exitCode: Int, message: String) : java.io.IOException(message)

    internal data class DownloadProgress(val downloadedBytes: Long, val totalBytes: Long? = null)

    internal fun downloadProgress(line: String): DownloadProgress? {
        if (!line.startsWith("AGCLIO_DOWNLOAD_BYTES ")) return null
        val parts = line.substringAfter(' ').trim().split(Regex("\\s+"))
        val downloaded = parts.getOrNull(0)?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val total = parts.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
        return DownloadProgress(downloaded, total)
    }

    internal fun downloadedBytes(line: String): Long? = downloadProgress(line)?.downloadedBytes

    internal suspend fun execute(
        context: Context, args: List<String>, timeoutSeconds: Long,
        trimOutput: Boolean = false, outputTailChars: Int? = null,
        targetRuntime: RuntimeEnvironment? = null, replyToLine: ((String) -> ByteArray?)? = null,
        executionId: String? = null, onOutput: suspend (String) -> Unit = {}
    ): LocalCommandResult {
        val app = context.applicationContext
        val binary = RustLocalBridge.componentExecutable(app)
        val argv = listOf(binary.absolutePath, "component-tool", SharedTools.root(app).absolutePath) + args
        val owner = targetRuntime ?: RuntimeEnvironments.native(app)
        val request = RuntimeLaunchRequest(argv, redirectErrorStream = true)
        val handle = owner.startOwned(app, request, launchPlan = AndroidHostRuntime.plan(app, request),
            executor = "android", executionId = executionId)
        try {
            return collectRuntimeCommand(handle, System.nanoTime(), timeoutSeconds, trimOutput,
                outputTailChars = outputTailChars, replyToLine = replyToLine, onLine = onOutput)
        } finally {
            if (handle.process.isAlive) withContext(NonCancellable + Dispatchers.IO) {
                check(handle.process.waitFor(15, TimeUnit.SECONDS)) { "Component worker cleanup unconfirmed" }
            }
        }
    }
}
