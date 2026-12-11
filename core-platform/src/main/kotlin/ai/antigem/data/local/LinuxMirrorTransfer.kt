package ai.antigem.data.local

import okhttp3.OkHttpClient
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Short inactivity timeout for the first pass, not a deadline for the full download. */
internal class LinuxMirrorTransfer(
    base: OkHttpClient,
    val fast: Boolean,
    connectTimeoutMs: Long = DEFAULT_FAST_CONNECT_TIMEOUT_MS,
    readTimeoutMs: Long = DEFAULT_FAST_READ_TIMEOUT_MS,
    writeTimeoutMs: Long = DEFAULT_FAST_WRITE_TIMEOUT_MS,
) {
    val client = if (fast) base.newBuilder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build() else base

    private val timedOut = AtomicBoolean(false)

    fun recordFailure(error: Throwable) {
        if (generateSequence(error) { it.cause }.any { it is InterruptedIOException }) markStalled()
    }

    fun markStalled() {
        if (fast) timedOut.set(true)
    }

    fun takeTimeout(): Boolean = timedOut.getAndSet(false)

    companion object {
        const val DEFAULT_FAST_CONNECT_TIMEOUT_MS = 4_000L
        const val DEFAULT_FAST_READ_TIMEOUT_MS = 6_000L
        const val DEFAULT_FAST_WRITE_TIMEOUT_MS = 4_000L
    }
}
