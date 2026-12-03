package ai.antigem.data.local

import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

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
    suspend fun emit() {
        val text = line.toString(Charsets.UTF_8.name()).removeSuffix("\r")
        line.reset()
        output.appendLine(text)
        if (outputTailChars != null && output.length > outputTailChars) {
            output.delete(0, output.length - outputTailChars)
        }
        onLine(text)
        replyToLine?.invoke(text)?.let { response ->
            process.outputStream.use { stream ->
                stream.write(response)
                stream.write('\n'.code)
                stream.flush()
            }
        }
    }

    try {
        require(stdin == null || replyToLine == null)
        if (replyToLine == null) {
            process.outputStream.use { stream ->
                stdin?.let { stream.write(it); stream.flush() }
            }
        }
        val input = process.inputStream
        val timeoutNanos = timeoutSeconds?.let(TimeUnit.SECONDS::toNanos)
        val readStarted = System.nanoTime()
        while (true) {
            coroutineContext.ensureActive()
            val available = input.available()
            val running = process.isAlive
            if (!running && available == 0 && input.available() == 0) break
            if (running && timeoutNanos != null && System.nanoTime() - readStarted >= timeoutNanos) {
                if (line.size() > 0) emit()
                output.appendLine("[Process timed out after ${timeoutSeconds}s]")
                return LocalCommandResult(124, output.toString().trim(), elapsedRuntimeMillis(startNanos))
            }
            if (available == 0) {
                if (running) delay(20)
                continue
            }
            val count = input.read(buffer, 0, minOf(buffer.size, available))
            if (count < 0) {
                if (running) delay(20) else break
                continue
            }
            received += count
            require(maxOutputBytes == null || received <= maxOutputBytes) { "Command output exceeded capture limit" }
            for (index in 0 until count) {
                val byte = buffer[index].toInt()
                when (byte) {
                    '\n'.code -> if (trimOutput || !previousCr) emit()
                    '\r'.code -> if (trimOutput) line.write(byte) else emit()
                    else -> line.write(byte)
                }
                previousCr = byte == '\r'.code
            }
        }
        if (line.size() > 0) emit()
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
