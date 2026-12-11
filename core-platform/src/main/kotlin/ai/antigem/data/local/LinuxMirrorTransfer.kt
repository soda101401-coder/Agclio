package ai.antigem.data.local

import okhttp3.OkHttpClient
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Short inactivity timeout for the first pass, not a deadline for the full download. */
internal class LinuxMirrorTransfer(base: OkHttpClient, val fast: Boolean) {
    val client = if (fast) base.newBuilder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .writeTimeout(1, TimeUnit.SECONDS)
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
}
