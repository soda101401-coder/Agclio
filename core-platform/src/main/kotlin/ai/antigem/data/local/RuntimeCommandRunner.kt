package ai.antigem.data.local

import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.channels.ClosedChannelException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

// Process.destroy() can close the Java pipes before the supervisor exits. Only
// translate that specific race; callbacks and unrelated I/O errors must escape.
private inline fun <T : Any> RuntimeStdioProcess.pipeIo(block: () -> T): T? = try {
    block()
} catch (failure: IOException) {
    if ((failure is ClosedChannelException || failure.message.equals("Stream closed", ignoreCase = true)) &&
        this is RuntimeExecutionHandle && status().stopRequested
    ) null else throw failure
}

/** Drains a managed noninteractive command without blocking coroutine cancellation. */
internal suspend fun collectRuntimeCommand(
    execution: RuntimeStdioProcess,
    startNanos: Long,
    timeoutSeconds: Long?,
    trimOutput: Boolean,
    stdin: ByteArray? = null,
    maxOutputBytes: Int? = null,
    outputTailChars: Int? = null,
    replyToLine: ((String) -> ByteArray?)? = null,
    onLine: suspend (String) -> Unit
): LocalCommandResult {
    val process = execution.process
    val output = StringBuilder()
    val line = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    var previousCr = false
    var received = 0L
    var replyClosed = false
    suspend fun emit(respond: Boolean = true) {
        val text = line.toString(Charsets.UTF_8.name()).removeSuffix("\r")
        line.reset()
        if (outputTailChars == null) {
            output.appendLine(text)
        } else if (outputTailChars > 0) {
            // Keep only the suffix that fits, without copying a whole long line into output.
            val retained = minOf(text.length, outputTailChars - 1)
            val drop = output.length - (outputTailChars - retained - 1)
            if (drop > 0) output.delete(0, drop)
            output.append(text, text.length - retained, text.length).append('\n')
        }
        onLine(text)
        if (!respond || replyClosed) return
        replyToLine?.invoke(text)?.let { response ->
            replyClosed = execution.pipeIo {
                val stream = process.outputStream
                stream.write(response)
                stream.write('\n'.code)
                stream.flush()
            } == null
        }
    }

    suspend fun interrupted(): LocalCommandResult {
        coroutineContext.ensureActive()
        if (line.size() > 0) emit(respond = false)
        val text = output.toString()
        // A collection result, never a native exit/cleanup receipt.
        return LocalCommandResult(143, if (trimOutput) text.trim() else text, elapsedRuntimeMillis(startNanos))
    }

    try {
        require(stdin == null || replyToLine == null)
        if (replyToLine == null) {
            execution.pipeIo {
                process.outputStream.use { stream ->
                    if (stdin != null) { stream.write(stdin); stream.flush() }
                }
            } ?: return interrupted()
        }
        val input = process.inputStream
        val timeoutNanos = timeoutSeconds?.let(TimeUnit.SECONDS::toNanos)
        val readStarted = System.nanoTime()
        while (true) {
            coroutineContext.ensureActive()
            val available = execution.pipeIo { input.available() } ?: return interrupted()
            val running = process.isAlive
            if (!running && available == 0) {
                val remaining = execution.pipeIo { input.available() } ?: return interrupted()
                if (remaining == 0) break
            }
            if (running && timeoutNanos != null && System.nanoTime() - readStarted >= timeoutNanos) {
                if (line.size() > 0) emit()
                output.appendLine("[Process timed out after ${timeoutSeconds}s]")
                return LocalCommandResult(124, output.toString().trim(), elapsedRuntimeMillis(startNanos))
            }
            if (available == 0) {
                if (running) delay(20)
                continue
            }
            val count = execution.pipeIo { input.read(buffer, 0, minOf(buffer.size, available)) }
                ?: return interrupted()
            if (count < 0) {
                if (running) delay(20) else break
                continue
            }
            received += count
            require(maxOutputBytes == null || received <= maxOutputBytes) { "Command output exceeded capture limit" }
            var lineStart = 0
            for (index in 0 until count) {
                val byte = buffer[index].toInt()
                if (byte == '\n'.code || (!trimOutput && byte == '\r'.code)) {
                    if (index > lineStart) line.write(buffer, lineStart, index - lineStart)
                    if (byte != '\n'.code || trimOutput || !previousCr) emit()
                    lineStart = index + 1
                }
                previousCr = byte == '\r'.code
            }
            if (lineStart < count) line.write(buffer, lineStart, count - lineStart)
            if (replyClosed) return interrupted()
        }
        if (line.size() > 0) emit()
        if (replyClosed) return interrupted()
        val text = output.toString()
        return LocalCommandResult(process.exitValue(), if (trimOutput) text.trim() else text, elapsedRuntimeMillis(startNanos))
    } finally {
        try {
            if (process.isAlive) execution.terminateTree()
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }
}

internal fun elapsedRuntimeMillis(startNanos: Long): Long =
    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
