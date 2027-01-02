package com.agclio.data.local

import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class RuntimeExecutionPhase(internal val terminal: Boolean) {
    LAUNCHING(false), RUNNING(false), STOPPING(false),
    EXITED(true), CANCELLED(true), FAILED(true), LOST(true)
}

/** Declared by the launch owner, never inferred from argv or process names. */
enum class RuntimeExecutionRole { UNSPECIFIED, COMMAND, ACP_SESSION, ACP_PROBE, ACP_TERMINAL, OPENCODE_SERVER, SHARED_BRIDGE, HOST_PTY }
enum class RuntimeExecutionAgent { AGY, CODEX, CLAUDE, OPENCODE, DSH, OTHER }

data class RuntimeExecutionOwner(
    val role: RuntimeExecutionRole = RuntimeExecutionRole.UNSPECIFIED,
    val agent: RuntimeExecutionAgent? = null,
    val conversationId: String? = null
) {
    init { require(conversationId == null || conversationId.length in 1..128 && conversationId.none { it.isISOControl() }) }
}

data class RuntimeExecutionStatus(
    val id: UUID,
    val phase: RuntimeExecutionPhase,
    val exitCode: Int? = null,
    val runtimeId: String? = null,
    val persistedId: String? = null,
    val stopRequested: Boolean = false,
    val owner: RuntimeExecutionOwner = RuntimeExecutionOwner(),
    val registeredAt: Long? = null,
    val exitObservedAt: Long? = null
)

data class PersistedRuntimeExecution(
    val id: String,
    val phase: RuntimeExecutionPhase,
    val revision: Int,
    val exitCode: Int?,
    val transport: String? = null,
    val cleanupConfirmed: Boolean = false,
    val leaseInactive: Boolean = false,
    val registeredAtMs: Long? = null
) {
    /** Outer-supervisor cleanup proof is independent of the guest exit result.
     * A failed command can be released only with an actual cleanup receipt. */
    internal fun confirmsCleanup(expectedId: String?, code: Int?, stdio: Boolean): Boolean =
        expectedId != null && id == expectedId && code != null && exitCode == code &&
            code in 0..255 && cleanupConfirmed && leaseInactive && revision >= 3 &&
            (if (stdio) transport == "stdio-v1" else transport in setOf("terminal-v1", "pty-v1")) &&
            (phase == RuntimeExecutionPhase.EXITED || phase == RuntimeExecutionPhase.FAILED ||
                phase == RuntimeExecutionPhase.CANCELLED && code == 143)
}

class RuntimeExecutionHandle internal constructor(
    val id: UUID,
    private val handle: RuntimeStdioProcess,
    override val persistedId: String? = null,
    val runtimeId: String? = null,
    val owner: RuntimeExecutionOwner = RuntimeExecutionOwner()
) : RuntimeStdioProcess {
    override val process: Process get() = handle.process
    private val stopping = AtomicBoolean()
    private val registeredAt = System.currentTimeMillis()
    private val exitObservedAt = java.util.concurrent.atomic.AtomicLong(0)

    // Only this live handle can share its attested native terminal receipt.
    // Never persist it or publish a transport exit as native cleanup evidence.
    private var stdioCompletion: PersistedRuntimeExecution? = null

    @Synchronized
    internal fun confirmedStdioCompletion(code: Int?, inspect: (String) -> PersistedRuntimeExecution?): PersistedRuntimeExecution? {
        val nativeId = persistedId ?: return null
        fun supervisorExited() = code != null && try { process.exitValue() == code }
            catch (_: IllegalThreadStateException) { false }
        if (supervisorExited()) {
            stdioCompletion?.takeIf { it.confirmsCleanup(nativeId, code, true) }?.let { return it }
        }
        val fresh = runCatching { inspect(nativeId) }.getOrNull()
        // Keep unknown, live, mismatched and unattested results uncached;
        // the other consumer can still perform its original fresh query.
        if (!supervisorExited() || fresh?.confirmsCleanup(nativeId, code, true) != true) return null
        stdioCompletion = fresh
        return fresh
    }

    fun status(): RuntimeExecutionStatus {
        val code = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            val requested = stopping.get()
            return RuntimeExecutionStatus(id, if (requested) RuntimeExecutionPhase.STOPPING else RuntimeExecutionPhase.RUNNING,
                runtimeId = runtimeId, persistedId = persistedId, stopRequested = requested, owner = owner, registeredAt = registeredAt)
        }
        // This is the transport process exit, not proof that every descendant
        // was reaped. Native registration remains the source for that phase.
        exitObservedAt.compareAndSet(0, System.currentTimeMillis())
        return RuntimeExecutionStatus(id, RuntimeExecutionPhase.EXITED, code, runtimeId, persistedId, stopping.get(),
            owner, registeredAt, exitObservedAt.get())
    }

    override fun terminateTree() {
        if (!stopping.compareAndSet(false, true)) return
        try {
            handle.terminateTree()
        } catch (failure: Exception) {
            stopping.set(false)
            throw failure
        }
    }
}

/** Process-local execution inventory. Completed entries contain metadata only,
 * never Process objects, streams, argv, or output. The native lease is separate. */
internal class RuntimeExecutionRegistry(private val completedLimit: Int = 128) {
    init { require(completedLimit > 0) }
    private val lock = Any()
    private val live = LinkedHashMap<UUID, RuntimeExecutionHandle>()
    private val completed = LinkedHashMap<UUID, RuntimeExecutionStatus>()
    private var closing = false

    private fun reapFinished() {
        val iterator = live.iterator()
        while (iterator.hasNext()) {
            val status = iterator.next().value.status()
            if (!status.phase.terminal) continue
            iterator.remove()
            completed[status.id] = status
            if (completed.size > completedLimit) completed.remove(completed.keys.first())
        }
    }

    fun start(recordId: String?, runtimeId: String?, owner: RuntimeExecutionOwner = RuntimeExecutionOwner(),
        launch: () -> RuntimeStdioProcess): RuntimeExecutionHandle {
        synchronized(lock) {
            if (closing) throw IOException("Runtime is shutting down")
        }
        val process = launch()
        val nativeId = process.persistedId
        if (recordId != null && nativeId != null && nativeId != recordId) {
            process.terminateTree()
            throw IOException("Runtime registration identity mismatch")
        }
        val handle = RuntimeExecutionHandle(UUID.randomUUID(), process, nativeId ?: recordId, runtimeId, owner)
        val accepted = synchronized(lock) {
            if (closing) false else {
                reapFinished()
                live[handle.id] = handle
                true
            }
        }
        if (!accepted) {
            handle.terminateTree()
            throw IOException("Runtime is shutting down")
        }
        return handle
    }

    /** Repeated inspection does not consume a terminal observation. */
    fun inspect(id: UUID): RuntimeExecutionStatus? = synchronized(lock) {
        val status = live[id]?.status() ?: return@synchronized completed[id]
        if (status.phase.terminal) {
            live.remove(id)
            completed[id] = status
            if (completed.size > completedLimit) completed.remove(completed.keys.first())
        }
        status
    }

    /** Bounded metadata history plus currently owned processes; no new stdio readers. */
    fun snapshot(): List<RuntimeExecutionStatus> = synchronized(lock) {
        reapFinished()
        live.values.map { it.status() } + completed.values.toList().asReversed()
    }

    fun cancel(id: UUID): Boolean {
        val handle = synchronized(lock) { live[id]?.takeIf { it.process.isAlive } } ?: return false
        handle.terminateTree()
        return true
    }

    fun cancelRuntime(runtimeId: String, onError: (UUID, Exception) -> Unit) {
        val handles = synchronized(lock) {
            reapFinished()
            live.values.filter { it.runtimeId == runtimeId }
        }
        for (handle in handles) {
            try {
                if (handle.process.isAlive) handle.terminateTree()
            } catch (error: Exception) { onError(handle.id, error) }
        }
    }

    fun shutdown(onError: (UUID, Exception) -> Unit) {
        val handles = synchronized(lock) {
            closing = true
            reapFinished()
            live.values.toList()
        }
        for (handle in handles) {
            try {
                if (handle.process.isAlive) handle.terminateTree()
            } catch (error: Exception) {
                onError(handle.id, error)
            }
        }
        // Do not turn a stop request into a terminal state or forget a live handle.
        synchronized(lock) { reapFinished() }
    }
}

/** App-process facade for the existing Go and Rust stdio launch paths. */
object RuntimeExecutions {
    private val registry = RuntimeExecutionRegistry()

    internal fun start(recordId: String? = null, runtimeId: String? = null,
        owner: RuntimeExecutionOwner = RuntimeExecutionOwner(), launch: () -> RuntimeStdioProcess): RuntimeExecutionHandle =
        registry.start(recordId, runtimeId, owner, launch)

    fun inspect(id: UUID): RuntimeExecutionStatus? = registry.inspect(id)
    fun snapshot(): List<RuntimeExecutionStatus> = registry.snapshot()

    fun cancel(id: UUID): Boolean = registry.cancel(id)

    internal fun cancelRuntime(runtimeId: String) = registry.cancelRuntime(runtimeId) { id, error ->
        Log.w("RuntimeExecutions", "Could not stop execution $id in $runtimeId", error)
    }

    internal fun onAppExit() = registry.shutdown { id, error ->
        Log.w("RuntimeExecutions", "Could not stop execution $id", error)
    }
}
