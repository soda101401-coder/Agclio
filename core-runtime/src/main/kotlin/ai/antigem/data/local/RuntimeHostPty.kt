package ai.antigem.data.local

import java.io.DataOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Byte offsets, not characters. A gap is explicit; a truncated suffix is not a screen snapshot. */
internal class RuntimeHostPtyHistory(private val capacity: Int = 256 * 1024) {
    init { require(capacity > 0) }
    private val ring = ByteArray(capacity)
    private var end = 0L
    data class Chunk(val start: Long, val end: Long, val next: Long, val gap: Boolean, val bytes: ByteArray)

    @Synchronized fun append(bytes: ByteArray, count: Int) {
        require(count in 0..bytes.size)
        val skip = (count - capacity).coerceAtLeast(0)
        var src = skip
        while (src < count) {
            val dst = ((end + src) % capacity).toInt()
            val n = minOf(count - src, capacity - dst)
            bytes.copyInto(ring, dst, src, src + n)
            src += n
        }
        end += count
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
    private fun enqueue(frame: ByteArray) {
        check(!finished && input.offer(frame)) { "PTY input unavailable or queue full" }
    }
    fun drainInput(process: Process) {
        val stream = DataOutputStream(process.outputStream)
        while (!finished && process.isAlive) {
            val frame = input.poll(100, TimeUnit.MILLISECONDS) ?: continue
            stream.writeInt(frame.size)
            stream.write(frame)
            stream.flush()
        }
    }
    fun finish() { finished = true; input.clear() }
}
