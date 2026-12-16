package ai.antigem.data.local

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class LinuxImageRoute<out T>(val label: String, val prepare: suspend () -> T)

internal suspend fun <T> imageStage(stage: String, action: suspend () -> T): T = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    currentCoroutineContext().ensureActive()
    throw IOException("$stage: ${imageFailureSummary(failure)}", failure)
}

private fun imageFailureSummary(error: Exception): String =
    // URLs returned by an upstream service can carry credentials in query strings.
    (error.message ?: error.javaClass.simpleName)
        .replace(Regex("""https?://\S+"""), "[URL]")
        .replace(Regex("""\s+"""), " ")
        .take(140)

internal fun linuxProbeRangeSize(header: String?): Long? {
    val match = Regex("""bytes 0-(\d+)/(\d+)""").matchEntire(header.orEmpty()) ?: return null
    val last = match.groupValues[1].toLongOrNull() ?: return null
    val total = match.groupValues[2].toLongOrNull() ?: return null
    return total.takeIf { it > 0 && last == minOf(it - 1, 31L) }
}

/** Discovery can overlap; the caller consumes one prepared route at a time. */
internal suspend fun <T, R : Any> raceLinuxImageRoutes(
    routes: List<LinuxImageRoute<T>>,
    cancelCalls: (Job) -> Unit,
    staggerMs: Long = 1_000L,
    discoveryBudgetMs: Long = 65_000L,
    install: suspend (T) -> R,
): R = coroutineScope {
    val completed = Channel<Pair<Int, Result<T>>>(routes.size + 1)
    val permits = Semaphore(3)
    val probes = routes.mapIndexed { index, route ->
        launch(Dispatchers.IO) {
            delay(staggerMs * index)
            permits.withPermit {
                val result = try {
                    Result.success(route.prepare())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    Result.failure(failure)
                }
                completed.trySend(index to result)
            }
        }
    }
    fun stopProbes() {
        probes.forEach { job ->
            job.cancel()
            cancelCalls(job)
        }
    }
    val deadline = launch {
        delay(discoveryBudgetMs)
        stopProbes()
        completed.trySend(-1 to Result.failure(IOException("Source testing deadline reached")))
    }
    val failures = linkedMapOf<Int, Exception>()
    try {
        for (attempt in routes.indices) {
            val (index, result) = completed.receive()
            if (index < 0) break
            val missed = result.exceptionOrNull()
            if (missed != null) {
                failures[index] = missed as Exception
            } else {
                try {
                    return@coroutineScope install(result.getOrThrow())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    failures[index] = failure
                }
            }
        }
        throw IOException(routes.indices.joinToString(" · ", prefix = "Image sources failed: ") { index ->
            "${routes[index].label}: ${failures[index]?.let(::imageFailureSummary) ?: "testing timed out"}"
        }).apply { failures.values.forEach(::addSuppressed) }
    } finally {
        deadline.cancel()
        stopProbes()
        completed.close()
    }
}
