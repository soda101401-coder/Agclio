package com.agclio.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One explicit foreground command in the existing :runtime PTY owner.
 * The caller persists the ticket before sending, and never resubmits it. */
object RunProcessHost {
    data class Ticket(val generation: String, val requestId: String, val runtimeId: String,
        val environment: String, val kind: RuntimeHostKind, val profile: String)

    val snapshots get() = RuntimeHostClient.snapshot
    fun supported(context: Context) = RustProcessRuntime.packaged(context)

    suspend fun prepare(context: Context, requestId: String, profile: String): Ticket = withContext(Dispatchers.IO) {
        val current = RuntimeHostClient.connect(context)
        val runtime = RuntimeEnvironments.current(context)
        val (env, kind) = when (runtime) {
            is RuntimeEnvironment.Termux -> "termux" to RuntimeHostKind.TERMUX_PTY
            is RuntimeEnvironment.IndependentLinux -> runtime.distro.container to RuntimeHostKind.LINUX_PTY
            else -> "android" to RuntimeHostKind.ANDROID_PTY
        }
        Ticket(current.generation, requestId, runtime.id, env, kind, profile)
    }

    suspend fun launch(context: Context, ticket: Ticket, folder: String?, command: String): RuntimeHostSession? =
        withContext(Dispatchers.IO) {
            val runtime = RuntimeEnvironments.current(context)
            check(runtime.id == ticket.runtimeId && AgentPersistentStorage.configuredProfile(context) == ticket.profile) {
                "Run owner changed before launch"
            }
            val linux = runtime as? RuntimeEnvironment.IndependentLinux
            val policy = linux?.executorSelection()?.executor?.let(LinuxExecutorSelector::policy)
                ?: LinuxExecPolicy.DEFAULT
            RuntimeHostClient.startRunPty(context, ticket.generation, ticket.requestId, linux?.distro, policy,
                folder, LocalTerminalManager.lastKnownRows, LocalTerminalManager.lastKnownCols,
                runtime is RuntimeEnvironment.Termux, command, ticket.profile)
            RuntimeHostClient.awaitPtySession(context, ticket.generation, ticket.requestId, 10_000) {
                it.phase == RuntimeHostPhase.RUNNING || !it.phase.active
            }?.takeIf { ticket.matches(it) }
        }

    fun Ticket.matches(record: RuntimeHostSession): Boolean =
        record.runOwned && record.generation == generation && record.requestId == requestId &&
            record.runProfile == profile &&
            (record.kind == kind && record.environment == environment ||
                record.phase == RuntimeHostPhase.FAILED && record.environment == "unknown")

    /** Cold reads are the actual journal; no process is started when all records are terminal. */
    suspend fun receipt(context: Context, ticket: Ticket, live: RuntimeHostSnapshot?): RuntimeHostSession? =
        withContext(Dispatchers.IO) {
            val record = live?.sessions?.firstOrNull { ticket.matches(it) }
                ?: if (live?.generation == ticket.generation)
                    runCatching { RuntimeHostClient.inspect(context, ticket.requestId) }.getOrNull()
                else null
            val known = record?.takeIf { ticket.matches(it) }
                ?: RuntimeHostJournal(context).lookup(ticket.requestId)?.takeIf { ticket.matches(it) }
                    ?.let { if (it.phase.active) it.copy(phase = RuntimeHostPhase.UNKNOWN) else it }
                ?: return@withContext null
            if (known.phase == RuntimeHostPhase.LOST || known.phase == RuntimeHostPhase.UNKNOWN) {
                // The service may have died after its last journal write. A native
                // terminal receipt for that exact execution can still settle it.
                val native = known.executionId?.let { id ->
                    runCatching { RustTerminalRuntime.inspect(context, id) }.getOrNull()
                }
                return@withContext settleLost(known, native)
            }
            known
        }

    internal fun settleLost(record: RuntimeHostSession, native: PersistedRuntimeExecution?): RuntimeHostSession {
        if (record.phase !in setOf(RuntimeHostPhase.LOST, RuntimeHostPhase.UNKNOWN) ||
            native?.confirmsCleanup(record.executionId, native.exitCode, false) != true) return record
        val phase = when (native.phase) {
            RuntimeExecutionPhase.CANCELLED -> RuntimeHostPhase.CANCELLED
            RuntimeExecutionPhase.FAILED -> RuntimeHostPhase.FAILED
            RuntimeExecutionPhase.EXITED -> if (native.exitCode == 0) RuntimeHostPhase.EXITED else RuntimeHostPhase.NONZERO
            else -> return record
        }
        // Native exit proof does not provide an actual wall-clock finish time.
        return record.copy(phase = phase, exitCode = native.exitCode, finishedAt = null)
    }

    suspend fun previousDirectExit(context: Context, executionId: String): PersistedRuntimeExecution? =
        withContext(Dispatchers.IO) {
            runCatching { RustTerminalRuntime.inspect(context, executionId) }.getOrNull()?.takeIf {
                it.confirmsCleanup(executionId, it.exitCode, false)
            }
        }

    suspend fun connect(context: Context) = withContext(Dispatchers.IO) {
        if (supported(context)) RuntimeHostClient.connect(context) else null
    }

    /** Attach only to this exact service generation, never start a replacement shell. */
    fun attach(context: Context, ticket: Ticket, record: RuntimeHostSession, folder: String, title: String): LocalPtySession? {
        if (!ticket.matches(record) || RuntimeHostClient.snapshot.value?.generation != ticket.generation ||
            record.kind != ticket.kind || record.environment != ticket.environment) return null
        return LocalTerminalManager.hostedTab(context, record, true, folder.takeIf(String::isNotBlank), title,
            showExitNotice = false)
    }

    suspend fun stop(context: Context, ticket: Ticket): Boolean = withContext(Dispatchers.IO) {
        val live = RuntimeHostClient.connect(context)
        if (live.generation != ticket.generation) return@withContext false
        val record = receipt(context, ticket, live) ?: return@withContext false
        if (!record.phase.active) return@withContext record.confirmedTerminalStop()
        RuntimeHostClient.stop(context, ticket.requestId, ticket.generation)
        RuntimeHostClient.awaitPtySession(context, ticket.generation, ticket.requestId, 15_000) {
            ticket.matches(it) && !it.phase.active
        }.confirmedTerminalStop()
    }
}
