package ai.antigem.data.local

import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class RuntimeExecutionPhase(internal val terminal: Boolean) {
    LAUNCHING(false), RUNNING(false), STOPPING(false),
    EXITED(true), CANCELLED(true), FAILED(true), LOST(true)
}

data class RuntimeExecutionStatus(
    val id: UUID,
    val phase: RuntimeExecutionPhase,
    val exitCode: Int? = null
)

data class PersistedRuntimeExecution(
    val id: String,
    val phase: RuntimeExecutionPhase,
    val revision: Int,
    val exitCode: Int?
)

class RuntimeExecutionHandle internal constructor(
    val id: UUID,
    private val handle: RuntimeStdioProcess,
    val persistedId: String? = null
) : RuntimeStdioProcess {
    override val process: Process get() = handle.process
    private val stopping = AtomicBoolean()

    fun status(): RuntimeExecutionStatus {
        val code = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            return RuntimeExecutionStatus(id, if (stopping.get()) RuntimeExecutionPhase.STOPPING else RuntimeExecutionPhase.RUNNING)
        }
        return RuntimeExecutionStatus(id, RuntimeExecutionPhase.EXITED, code)
    }

    override fun terminateTree() {
        if (stopping.compareAndSet(false, true)) handle.terminateTree()
    }
}

/** App-process registry for the existing Go and Rust stdio launch paths. */
object RuntimeExecutions {
    private val lock = Any()
    private val live = mutableMapOf<UUID, RuntimeExecutionHandle>()
    private var closing = false

    internal fun start(recordId: String? = null, launch: () -> RuntimeStdioProcess): RuntimeExecutionHandle {
        synchronized(lock) {
            if (closing) throw IOException("Runtime is shutting down")
        }
        val handle = RuntimeExecutionHandle(UUID.randomUUID(), launch(), recordId)
        val accepted = synchronized(lock) {
            if (closing) false else {
                live.values.removeAll { !it.process.isAlive }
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

    /** Queries an execution still owned by this app process. Never opens new stdio readers. */
    fun inspect(id: UUID): RuntimeExecutionStatus? = synchronized(lock) {
        val status = live[id]?.status()
        if (status?.phase?.terminal == true) live.remove(id)
        status
    }

    fun recentTerminalExecutionIds(context: Context): List<String> = RustTerminalRuntime.recentIds(context)

    /** Blocking query of a native terminal attempt, including after app restart. */
    fun inspectPersistedTerminal(context: Context, id: String): PersistedRuntimeExecution? =
        RustTerminalRuntime.inspect(context, id)

    fun cancel(id: UUID): Boolean {
        val handle = synchronized(lock) { live[id]?.takeIf { it.process.isAlive } } ?: return false
        handle.terminateTree()
        return true
    }

    internal fun onAppExit() {
        val handles = synchronized(lock) {
            closing = true
            live.values.toList().also { live.clear() }
        }
        for (handle in handles) {
            try {
                if (handle.process.isAlive) handle.terminateTree()
            } catch (error: Exception) {
                Log.w("RuntimeExecutions", "Could not stop execution ${handle.id}", error)
            }
        }
    }
}
