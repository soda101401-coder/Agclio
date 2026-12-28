package com.agclio.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Shared Android-side process-lease and startup-log helper for Rust-hosted local CLIs.
 *
 * Centralizes the `acquireTicket -> arm -> replayBind -> seal-unused / watchUntilReaped`
 * sequence and sensitive-token log redaction so per-CLI facades do not duplicate lease
 * supervision or startup error enrichment.
 */
internal object RustHostProcessLease {
    data class BoundLease<T>(
        val result: T,
        val executionId: String,
        val reused: Boolean,
    )

    class RedactedLogRing(private val maxLines: Int) {
        private val lock = Any()
        private val lines = ArrayDeque<String>(maxLines)

        fun append(line: String) {
            val trimmed = redactSensitive(line).trim()
            if (trimmed.isEmpty()) return
            synchronized(lock) {
                if (lines.size >= maxLines) lines.removeFirst()
                lines.addLast(trimmed)
            }
        }

        fun clear() {
            synchronized(lock) { lines.clear() }
        }

        fun snapshot(): List<String> = synchronized(lock) { lines.toList() }
    }

    private val TOKEN_QUERY_REGEX = Regex("""(\?token=)[^\s&]+""")
    private val BEARER_REGEX = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*""")
    private val SECRET_KV_REGEX = Regex("""(?i)((?:token|secret|password|credential|api[_-]?key)\s*[:=]\s*)\S+""")

    suspend fun <T> bindWithLease(
        context: Context,
        runtime: RuntimeEnvironment,
        host: RustLocalBridge.Session,
        leaseThreadName: String,
        replayOnIoError: Boolean = true,
        beforeArm: (suspend () -> Unit)? = null,
        checkActive: () -> Unit = {},
        onExecutorSwitch: ((executionId: String) -> Unit)? = null,
        onTerminal: (() -> Unit)? = null,
        onObservationEnded: (() -> Unit)? = null,
        onFailureCleanup: (suspend (executionId: String, failure: Throwable) -> Unit)? = null,
        executionIdOf: (T) -> String? = { null },
        invokeBind: suspend (executionId: String) -> T,
    ): BoundLease<T> {
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        onExecutorSwitch?.let { callback -> ticket.onExecutorSwitch { callback(ticket.executionId) } }
        var armed = false
        var reused = false
        return try {
            beforeArm?.invoke()
            checkActive()
            ticket.arm()
            armed = true
            val result = if (replayOnIoError) {
                host.replayBind({
                    currentCoroutineContext().ensureActive()
                    checkActive()
                }) {
                    invokeBind(ticket.executionId)
                }
            } else {
                invokeBind(ticket.executionId)
            }
            val returnedId = executionIdOf(result)
            reused = returnedId != null && returnedId != ticket.executionId
            if (reused) {
                ticket.finishSealedUnused()
                onObservationEnded?.invoke()
            }
            BoundLease(result = result, executionId = ticket.executionId, reused = reused)
        } catch (failure: Throwable) {
            if (armed && onFailureCleanup != null) {
                withContext(NonCancellable) {
                    runCatching { onFailureCleanup(ticket.executionId, failure) }
                        .onFailure(failure::addSuppressed)
                }
            }
            throw failure
        } finally {
            if (!reused) {
                ticket.watchUntilReaped(
                    host = host,
                    threadName = leaseThreadName,
                    onTerminal = onTerminal,
                    onObservationEnded = onObservationEnded,
                )
            }
        }
    }

    fun redactSensitive(line: String): String = line
        .replace(TOKEN_QUERY_REGEX, "$1[REDACTED]")
        .replace(BEARER_REGEX, "$1[REDACTED]")
        .replace(SECRET_KV_REGEX, "$1[REDACTED]")

    fun selectLoopbackPort(preferredPort: Int): Int {
        if (preferredPort in 1..65535 && isLoopbackPortAvailable(preferredPort)) return preferredPort
        return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }

    private fun isLoopbackPortAvailable(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
    } catch (_: IOException) {
        false
    }

    fun extractLaunchToken(rawUrl: String): String? {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        val query = uri.rawQuery ?: return null
        return query.split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            .firstOrNull { it.first == "token" }
            ?.second
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
    }

    fun readRecentLogLines(
        log: File,
        maxLines: Int = 80,
        maxBytes: Long = 16L * 1024L,
    ): List<String> = runCatching {
        if (!log.isFile || log.length() <= 0L) return@runCatching emptyList()
        val text = RandomAccessFile(log, "r").use { file ->
            val start = (file.length() - maxBytes).coerceAtLeast(0L)
            file.seek(start)
            val bytes = ByteArray((file.length() - start).toInt())
            file.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
        text.lines().asReversed().asSequence()
            .map { redactSensitive(it).trim() }
            .filter { it.isNotEmpty() }
            .take(maxLines)
            .toList()
            .asReversed()
    }.getOrDefault(emptyList())

    suspend fun enrichStartupFailure(failure: Throwable, log: File): Throwable {
        if (failure is CancellationException) return failure
        val raw = failure.message.orEmpty()
        if (raw.isBlank()) return failure
        if (!log.isFile || log.length() == 0L) runCatching { delay(120L) }
        val base = raw.replace(Regex("""\.?\s*Startup log:\s*\S+"""), "").trim().trimEnd('.')
        val excerpt = readRecentLogLines(log, maxLines = 6)
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
            ?.takeLast(500)
        val enriched = when {
            excerpt != null -> "$base\n$excerpt"
            raw.contains("Startup log:") -> "$base（启动日志为空，可能是残留进程冲突或进程提前退出）"
            else -> return failure
        }
        return IOException(enriched, failure)
    }
}
