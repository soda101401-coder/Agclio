package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RuntimeExecutionOwner
import ai.antigem.data.local.RuntimeExecutionRole
import ai.antigem.data.local.RuntimeStdioProcess
import ai.antigem.protocol.acp.AcpTerminalCreate
import ai.antigem.protocol.acp.AcpTerminalExit
import ai.antigem.protocol.acp.AcpTerminalOutput
import ai.antigem.protocol.acp.AcpTerminalRequestException
import ai.antigem.protocol.acp.AcpV1TerminalHandler
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import kotlinx.coroutines.*

/** Optional ACP v1 adapter. Uses the already pinned RuntimeEnvironment and its
 * execution registry; never launches another supervisor or a shell wrapper.
 * The caller must validate canonical session roots and obtain independent client
 * authorization for the exact command, arguments, cwd and environment before
 * returning an approved launch request. No production provider opts in yet. */
internal class AcpRuntimeTerminals(
    private val sessionId: String,
    runtime: RuntimeEnvironment,
    private val authorize: suspend (AcpTerminalCreate) -> RuntimeLaunchRequest?,
) : AcpV1TerminalHandler {
    init {
        require(sessionId.isNotBlank())
        require(runtime.identity.type in setOf(RuntimeEnvironmentType.ANDROID_NATIVE,
            RuntimeEnvironmentType.INDEPENDENT_LINUX) && runtime.supportsStdio)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startCommand = runtime::start
    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    private val released = linkedMapOf<String, AcpTerminalOutput>()
    private var creating = 0
    private var closed = false

    private class Entry(val handle: RuntimeStdioProcess, val buffer: AcpTerminalByteTail) {
        val exit = CompletableDeferred<AcpTerminalExit>()
        @Volatile var finalOutput: AcpTerminalOutput? = null
    }

    private fun reject(message: String): Nothing = throw AcpTerminalRequestException(-32000, message)
    private fun verifySession(session: String) {
        if (session != sessionId) reject("Terminal does not belong to this session")
    }
    private fun entry(session: String, id: String): Entry {
        verifySession(session)
        return synchronized(lock) { entries[id] } ?: reject("Unknown terminal")
    }

    override suspend fun create(request: AcpTerminalCreate): String {
        verifySession(request.sessionId)
        synchronized(lock) {
            if (closed || entries.size + creating >= 8) reject("Terminal capacity unavailable")
            creating++
        }
        try {
            val approved = authorize(request) ?: reject("Client terminal permission denied")
            currentCoroutineContext().ensureActive()
            // Authorization must bind the exact argv/env and an explicit cwd;
            // only the runtime's normal workspace mapping may be added.
            if (approved.argv != listOf(request.command) + request.args ||
                approved.environment != request.environment || approved.workingDirectory == null ||
                (request.cwd != null && approved.workingDirectory != request.cwd)) {
                reject("Approved terminal launch does not match request")
            }
            synchronized(lock) { if (closed) reject("Terminal connection closed") }
            val limit = (request.outputByteLimit ?: 256 * 1024L).coerceIn(0L, 1024 * 1024L).toInt()
            val id = UUID.randomUUID().toString()
            val handle = startCommand(approved.copy(redirectErrorStream = true,
                owner = RuntimeExecutionOwner(RuntimeExecutionRole.ACP_TERMINAL)))
            val entry = Entry(handle, AcpTerminalByteTail(limit))
            val accepted = synchronized(lock) {
                if (closed) false else { entries[id] = entry; true }
            }
            if (!accepted) {
                runCatching { handle.terminateTree() }
                reject("Terminal connection closed")
            }
            scope.launch { collect(entry) }
            try {
                currentCoroutineContext().ensureActive()
                return id
            } catch (cancelled: CancellationException) {
                // A withdrawn create must not orphan an unreturned command.
                scope.launch { runCatching { release(sessionId, id) } }
                throw cancelled
            }
        } finally {
            synchronized(lock) { creating-- }
        }
    }

    private suspend fun collect(entry: Entry) {
        val process = entry.handle.process
        try {
            process.outputStream.close()
            val buffer = ByteArray(4096)
            val input = process.inputStream
            // The owned Rust supervisor reaps the command tree before exit.
            // Never block on EOF from an inherited output descriptor.
            while (true) {
                val available = input.available()
                if (available == 0) {
                    if (!process.isAlive && input.available() == 0) break
                    delay(20)
                    continue
                }
                val count = input.read(buffer, 0, minOf(available, buffer.size))
                if (count > 0) entry.buffer.append(buffer, count)
                else if (count < 0) {
                    if (!process.isAlive) break
                    delay(20)
                }
            }
            val code = process.exitValue()
            // Rust reserves 125 for supervisor failure; 128+n is ambiguous.
            // Do not manufacture a signal or a confirmed exit code.
            if (code == 125) reject("Terminal supervisor completion unconfirmed")
            val exit = AcpTerminalExit(exitCode = code.takeIf { it in 0..127 })
            entry.finalOutput = entry.buffer.snapshot(true).copy(exitStatus = exit)
            entry.exit.complete(exit)
        } catch (failure: Exception) {
            runCatching { if (process.isAlive) entry.handle.terminateTree() }
            entry.exit.completeExceptionally(AcpTerminalRequestException(-32000, "Terminal completion unconfirmed"))
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }

    override suspend fun output(sessionId: String, terminalId: String): AcpTerminalOutput {
        val entry = entry(sessionId, terminalId)
        return entry.finalOutput ?: entry.buffer.snapshot(false)
    }

    override suspend fun waitForExit(sessionId: String, terminalId: String): AcpTerminalExit =
        entry(sessionId, terminalId).exit.await()

    private suspend fun stop(entry: Entry) {
        if (entry.handle.process.isAlive) entry.handle.terminateTree()
        // A stop request alone is not a completed exit.
        withTimeoutOrNull(5_000) { entry.exit.await() } ?: reject("Terminal stop unconfirmed")
    }

    override suspend fun kill(sessionId: String, terminalId: String) {
        stop(entry(sessionId, terminalId))
    }

    override suspend fun release(sessionId: String, terminalId: String) {
        val entry = entry(sessionId, terminalId)
        stop(entry)
        synchronized(lock) {
            if (entries[terminalId] === entry) {
                entries.remove(terminalId)
                entry.finalOutput?.let { released[terminalId] = it }
                while (released.size > 8) released.remove(released.keys.first())
            }
        }
    }

    /** Read-only presentation snapshot. Released IDs are not valid RPC targets.
     * UI must neutralize control sequences and must not replay bytes as input. */
    fun presentationOutput(terminalId: String): AcpTerminalOutput? = synchronized(lock) {
        entries[terminalId]?.let { it.finalOutput ?: it.buffer.snapshot(false) } ?: released[terminalId]
    }

    override fun close() {
        val ids = synchronized(lock) {
            if (closed) return
            closed = true
            entries.keys.toList()
        }
        scope.launch {
            // Independent cleanup; one stuck command must not delay the others.
            coroutineScope {
                ids.forEach { id -> launch { runCatching { release(sessionId, id) } } }
            }
            // No new operations can be admitted. Rust retains actual process
            // ownership even if the release could not be confirmed.
            synchronized(lock) { released.clear() }
        }
    }
}

/** Bounded UTF-8 byte suffix. Drop partial leading characters after truncation;
 * retain incomplete trailing characters until further bytes arrive or exit. */
internal class AcpTerminalByteTail(private val capacity: Int) {
    init { require(capacity >= 0) }
    private val ring = ByteArray(capacity)
    private var total = 0L

    @Synchronized fun append(bytes: ByteArray, count: Int) {
        require(count in 0..bytes.size)
        if (capacity > 0) {
            var source = (count - capacity).coerceAtLeast(0)
            while (source < count) {
                val target = ((total + source) % capacity).toInt()
                val n = minOf(count - source, capacity - target)
                bytes.copyInto(ring, target, source, source + n)
                source += n
            }
        }
        total += count
    }

    @Synchronized fun snapshot(finished: Boolean): AcpTerminalOutput {
        var truncated = total > capacity
        if (capacity == 0) return AcpTerminalOutput("", truncated)
        val start = (total - capacity).coerceAtLeast(0)
        val bytes = ByteArray((total - start).toInt()) { ring[((start + it) % capacity).toInt()] }
        var first = 0
        if (truncated) while (first < bytes.size && (bytes[first].toInt() and 0xc0) == 0x80) first++
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val output = CharBuffer.allocate(bytes.size.coerceAtLeast(1))
        decoder.decode(ByteBuffer.wrap(bytes, first, bytes.size - first), output, finished)
        if (finished) decoder.flush(output)
        output.flip()
        // Replacement characters can expand malformed input beyond the byte cap.
        val encoded = output.toString().toByteArray(Charsets.UTF_8)
        var cut = (encoded.size - capacity).coerceAtLeast(0)
        if (cut > 0) {
            truncated = true
            while (cut < encoded.size && (encoded[cut].toInt() and 0xc0) == 0x80) cut++
        }
        return AcpTerminalOutput(String(encoded, cut, encoded.size - cut, Charsets.UTF_8), truncated)
    }
}
