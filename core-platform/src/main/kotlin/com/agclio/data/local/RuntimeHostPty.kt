package com.agclio.data.local

import java.io.DataOutputStream
import java.io.IOException
import java.nio.channels.ClosedChannelException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Byte offsets, not characters. A gap is explicit; a truncated suffix is not a screen snapshot. */
internal class RuntimeHostPtyHistory(private val capacity: Int = 256 * 1024) {
    init { require(capacity > 0) }
    // Most terminals produce far less than the replay limit. Grow only as output arrives.
    private var ring = ByteArray(0)
    private var end = 0L
    data class Chunk(val start: Long, val end: Long, val next: Long, val gap: Boolean, val bytes: ByteArray)

    @Synchronized fun append(bytes: ByteArray, count: Int) {
        require(count in 0..bytes.size)
        val required = minOf(capacity.toLong(), end + count).toInt()
        if (required > ring.size) {
            val grown = maxOf(required.toLong(), ring.size.toLong() * 2, 4096L)
                .coerceAtMost(capacity.toLong()).toInt()
            ring = ring.copyOf(grown)
        }
        val skip = (count - capacity).coerceAtLeast(0)
        var src = skip
        while (src < count) {
            val dst = ((end + src) % capacity).toInt()
            val n = minOf(count - src, capacity - dst)
            bytes.copyInto(ring, dst, src, src + n)
            src += n
        }
        end += count
        if (count > 0) (this as Object).notifyAll()
    }

    @Synchronized fun notifyClosed() {
        (this as Object).notifyAll()
    }

    /** Wait up to [timeoutMs] for bytes beyond [offset] or until [isActive] becomes false. */
    @Synchronized fun awaitData(offset: Long, timeoutMs: Long, isActive: () -> Boolean) {
        if (offset < end || !isActive()) return
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        while (offset >= end && isActive()) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0L) break
            try {
                (this as Object).wait(remainingMs)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    @Synchronized fun read(offset: Long, limit: Int = RuntimeHostProtocol.MAX_PTY_CHUNK): Chunk {
        require(offset in 0..end && limit in 1..RuntimeHostProtocol.MAX_PTY_CHUNK)
        val start = (end - capacity).coerceAtLeast(0)
        // Don't feed a new emulator an arbitrary truncated ANSI/UTF-8 suffix.
        if (offset < start) return Chunk(start, end, end, true, ByteArray(0))
        val bytes = ByteArray(minOf(end - offset, limit.toLong()).toInt())
        var out = 0
        while (out < bytes.size) {
            val src = ((offset + out) % capacity).toInt()
            val n = minOf(bytes.size - out, capacity - src)
            ring.copyInto(bytes, out, src, src + n)
            out += n
        }
        return Chunk(start, end, offset + bytes.size, false, bytes)
    }
}

/** One bounded input queue and one writer per actual supervisor. Reads never wait for a UI. */
internal class RuntimeHostPty {
    val history = RuntimeHostPtyHistory()
    private val input = ArrayBlockingQueue<ByteArray>(32)
    private val finishSentinel = ByteArray(0)
    @Volatile var finished = false
        private set
    fun write(bytes: ByteArray) {
        require(bytes.size in 1..RuntimeHostProtocol.MAX_PTY_INPUT)
        enqueue(byteArrayOf(1) + bytes)
    }
    fun resize(rows: Int, cols: Int) {
        require(rows in 1..65535 && cols in 1..65535)
        enqueue(byteArrayOf(2, (rows ushr 8).toByte(), rows.toByte(), (cols ushr 8).toByte(), cols.toByte()))
    }
    @Synchronized private fun enqueue(frame: ByteArray) {
        check(!finished && input.offer(frame)) { "PTY input unavailable or queue full" }
    }
    fun drainInput(process: Process) {
        val stream = DataOutputStream(process.outputStream)
        while (!finished && process.isAlive) {
            val frame = input.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (frame.isEmpty() || finished || !process.isAlive) break
            stream.writeInt(frame.size)
            stream.write(frame)
            stream.flush()
        }
    }
    @Synchronized fun finish() {
        finished = true
        input.clear()
        input.offer(finishSentinel)
        history.notifyClosed()
    }
}

/** Bound draining after the supervisor exits, even if an unexpected inherited
 * descriptor keeps writing. A false result is output uncertainty, not proof
 * of failed process cleanup. */
internal class RuntimePostExitDrain(
    private val maxBytes: Long = 1024L * 1024,
    private val maxNanos: Long = TimeUnit.SECONDS.toNanos(2),
    private val clock: () -> Long = System::nanoTime
) {
    private var start: Long? = null
    private var bytes = 0L
    fun allow(alive: Boolean, available: Int): Boolean {
        if (alive) return true
        val now = clock()
        val began = start ?: now.also { start = it }
        return available <= 0 || (bytes < maxBytes && now - began < maxNanos)
    }
    fun received(count: Int) { if (start != null && count > 0) bytes += count }
}

/** The supervisor's actual exit is the completion boundary. Retained pipe
 * descriptors must not make a finished terminal depend on an unrelated EOF.
 * One consumer reads available bytes; native ownership still handles reaping. */
/**
 * Waits in the kernel via poll(2) when backed by a real FileInputStream on Android so idle PTYs
 * consume 0% CPU while waking immediately on output. Returns true if poll(2) was used.
 */
private fun pollPipeReadable(input: java.io.InputStream, timeoutMs: Int): Boolean {
    val fis = input as? java.io.FileInputStream ?: return false
    return try {
        val fd = fis.fd
        if (!fd.valid()) return false
        val pfd = android.system.StructPollfd().apply {
            this.fd = fd
            this.events = android.system.OsConstants.POLLIN.toShort()
        }
        try {
            android.system.Os.poll(arrayOf(pfd), timeoutMs)
        } catch (e: android.system.ErrnoException) {
            if (e.errno != android.system.OsConstants.EINTR) return false
        }
        true
    } catch (_: Throwable) {
        false
    }
}

// Android may close a Java pipe after the native supervisor has exited.
// Keep output uncertainty explicit and still require its real cleanup receipt.
private inline fun <T : Any> Process.ptyPipeIo(block: () -> T): T? = try {
    block()
} catch (failure: IOException) {
    if (!isAlive && (failure is ClosedChannelException || failure.message.equals("Stream closed", ignoreCase = true))) null
    else throw failure
}

internal suspend fun drainRuntimePtyOutput(
    process: Process,
    history: RuntimeHostPtyHistory,
    drain: RuntimePostExitDrain = RuntimePostExitDrain(),
    onActivity: (() -> Unit)? = null
): Boolean {
    val input = process.inputStream
    val buffer = ByteArray(RuntimeHostProtocol.MAX_PTY_CHUNK)
    var idlePolls = 0
    while (true) {
        coroutineContext.ensureActive()
        val alive = process.isAlive
        val available = process.ptyPipeIo { input.available() } ?: return false
        if (!drain.allow(alive, available)) return false
        if (available <= 0) {
            if (!alive && (process.ptyPipeIo { input.available() } ?: return false) == 0) return true
            if (alive && pollPipeReadable(input, 250)) {
                idlePolls = 0
                continue
            }
            idlePolls++
            delay(
                when {
                    idlePolls <= 10 -> 1L
                    idlePolls <= 30 -> 5L
                    else -> 25L
                }
            )
            continue
        }
        idlePolls = 0
        val count = process.ptyPipeIo { input.read(buffer, 0, minOf(available, buffer.size)) } ?: return false
        if (count > 0) {
            history.append(buffer, count)
            drain.received(count)
            onActivity?.invoke()
        } else if (!process.isAlive) return true
        else delay(20)
    }
}
