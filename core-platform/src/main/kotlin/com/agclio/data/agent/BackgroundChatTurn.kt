package com.agclio.data.agent

import android.content.Context
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.LinuxMaintenanceTransaction
import com.agclio.data.local.RustPublicServices
import com.agclio.domain.util.toHexString
import android.system.Os
import android.system.OsConstants
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** An already-owned live turn, never a means of sending input or starting an Agent. */
class LiveBackgroundTurn(
    val fingerprint: String,
    val isActive: suspend () -> Boolean,
    val requestStop: suspend () -> Boolean,
    val changes: Flow<*> = emptyFlow<Any>(),
    val readback: BackgroundReadback? = null,
    val terminalEvidence: suspend () -> BackgroundTurnPhase? = { null },
)

enum class BackgroundTurnPhase {
    RETAINING, CHECK_STATUS, STOP_REQUESTED, STOP_UNCONFIRMED, REVOKED, ENDED, WINDOW_ELAPSED,
    NATIVE_RUNNING, NATIVE_WAITING, COMPLETED, INTERRUPTED, FAILED
}

/** Only opaque digests, never native IDs, credentials, or project paths. */
data class BackgroundReadback(val stableScope: String, val turn: String) {
    init {
        require(stableScope.isBackgroundDigest() && turn.isBackgroundDigest())
    }
}

private fun String.isBackgroundDigest() = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }

internal fun BackgroundTurnPhase.isReadbackEvidence() = when (this) {
    BackgroundTurnPhase.NATIVE_RUNNING, BackgroundTurnPhase.NATIVE_WAITING,
    BackgroundTurnPhase.COMPLETED, BackgroundTurnPhase.INTERRUPTED, BackgroundTurnPhase.FAILED -> true
    else -> false
}

internal fun BackgroundTurnPhase.isTerminalEvidence() = when (this) {
    BackgroundTurnPhase.COMPLETED, BackgroundTurnPhase.INTERRUPTED, BackgroundTurnPhase.FAILED -> true
    else -> false
}

internal fun BackgroundTurnPhase.afterProcessLoss(): BackgroundTurnPhase =
    when (this) {
        BackgroundTurnPhase.RETAINING, BackgroundTurnPhase.NATIVE_RUNNING,
        BackgroundTurnPhase.NATIVE_WAITING -> BackgroundTurnPhase.CHECK_STATUS
        else -> this
    }

data class BackgroundTurnReceipt(
    val chat: String,
    val leaseId: String,
    val owner: String,
    val phase: BackgroundTurnPhase,
    val readback: BackgroundReadback? = null,
    val revoked: Boolean = false,
) {
    internal fun authorizes(expected: BackgroundTurnReceipt): Boolean =
        this == expected && !revoked && phase == BackgroundTurnPhase.RETAINING
    fun canReadBack(): Boolean = readback != null && phase != BackgroundTurnPhase.RETAINING && !phase.isTerminalEvidence()
    internal fun blocksRetain(turn: LiveBackgroundTurn): Boolean =
        (revoked || phase.isTerminalEvidence() || phase == BackgroundTurnPhase.ENDED ||
            phase == BackgroundTurnPhase.WINDOW_ELAPSED) &&
            (owner == turn.fingerprint || readback != null && readback == turn.readback)

    /** Read-only UI hint. Claiming the lease still validates ownership and lifecycle. */
    fun allowsMenuProposal(turn: LiveBackgroundTurn): Boolean =
        phase != BackgroundTurnPhase.RETAINING && !blocksRetain(turn)

    internal fun encode(): String = listOf(chat, leaseId, owner, phase.name,
        readback?.stableScope.orEmpty(), readback?.turn.orEmpty(), if (revoked) "1" else "0").joinToString(":")

    companion object {
        internal fun decode(data: String): BackgroundTurnReceipt? = runCatching {
            val values = data.split(':')
            require(values.size == 4 || values.size == 7)
            require(values[0].isBackgroundDigest() && values[2].isBackgroundDigest())
            UUID.fromString(values[1])
            val phase = BackgroundTurnPhase.valueOf(values[3])
            val readback = values.getOrNull(4)?.takeIf { it.isNotEmpty() }?.let {
                BackgroundReadback(it, values[5])
            }
            val revoked = values.getOrNull(6) == "1" || phase in setOf(
                BackgroundTurnPhase.STOP_REQUESTED, BackgroundTurnPhase.STOP_UNCONFIRMED, BackgroundTurnPhase.REVOKED)
            BackgroundTurnReceipt(values[0], values[1], values[2], phase.afterProcessLoss(), readback, revoked)
        }.getOrNull()
    }
}

/** One bounded retention lease. The journal never contains prompt, path, model key or account material.
 * Restoring the journal after process loss cannot reauthorize work; provider reconciliation is read-only. */
object BackgroundChatTurn {
    private const val RETENTION_CHECK_MINUTES = 10
    private const val RETENTION_CHECK_COUNT = 12
    const val MAX_RETENTION_MINUTES = RETENTION_CHECK_MINUTES * RETENTION_CHECK_COUNT
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val state = MutableStateFlow<BackgroundTurnReceipt?>(null)
    val receipt = state.asStateFlow()
    private var loaded = false
    private var current: LiveBackgroundTurn? = null
    private var monitor: Job? = null
    private var timer: Job? = null

    /** The app supplies its existing foreground service. This hook is called only by a visible user action. */
    @Volatile var ensureForeground: ((Context) -> Boolean)? = null

    fun chatKey(context: Context, conversationId: String): String =
        fingerprint(AgentPersistentStorage.configuredProfile(context), RuntimeEnvironments.current(context).id, conversationId)
    fun fingerprint(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            val bytes = part.encodeToByteArray()
            digest.update(bytes.size.toString().encodeToByteArray())
            digest.update(':'.code.toByte())
            digest.update(bytes)
        }
        return digest.digest().toHexString()
    }

    /** Stable registered project/install identity, deliberately independent of bridge generation. */
    fun projectScope(context: Context, runtime: RuntimeEnvironment, workingDirectory: String): String? = runCatching {
        val distro = RuntimeEnvironments.independentDistro(runtime) ?: return null
        val install = LinuxMaintenanceTransaction.environmentIdentity(context, distro) ?: return null
        val host = RustPublicServices.projectPath(context, workingDirectory, false)
        val project = Os.lstat(host)
        require(OsConstants.S_ISDIR(project.st_mode))
        fingerprint(runtime.id, install, host, project.st_dev.toString(), project.st_ino.toString())
    }.getOrNull()

    private fun prefs(context: Context) = context.getSharedPreferences("local_background_turn_receipt", Context.MODE_PRIVATE)
    private fun save(context: Context, value: BackgroundTurnReceipt): Boolean =
        prefs(context).edit().putString("receipt", value.encode()).commit()

    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        val raw = prefs(context).getString("receipt", null) ?: return
        val value = BackgroundTurnReceipt.decode(raw) ?: return
        save(context, value)
        state.value = value
    }

    fun initialize(context: Context) {
        val app = context.applicationContext
        scope.launch { mutex.withLock { load(app) } }
    }

    suspend fun retain(context: Context, conversationId: String, turn: LiveBackgroundTurn): Boolean =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val app = context.applicationContext
            mutex.withLock {
                load(app)
                if (current != null || !turn.fingerprint.isBackgroundDigest() ||
                    state.value?.blocksRetain(turn) == true || !active(turn) || ensureForeground?.invoke(app) != true || !active(turn)) return@withLock false
                val value = BackgroundTurnReceipt(chatKey(app, conversationId), UUID.randomUUID().toString(),
                    turn.fingerprint, BackgroundTurnPhase.RETAINING, turn.readback)
                if (!save(app, value)) return@withLock false
                current = turn
                state.value = value
                monitor = scope.launch {
                    turn.changes.collect {
                        if (!active(turn)) {
                            // End of the in-process lease is not proof of remote completion.
                            val outcome = withTimeoutOrNull(1_500L) { turn.terminalEvidence() }
                                ?.takeIf { it.isTerminalEvidence() }
                            release(app, value.leaseId, outcome ?: if (value.readback != null)
                                BackgroundTurnPhase.CHECK_STATUS else BackgroundTurnPhase.ENDED)
                        }
                    }
                }
                timer = scope.launch {
                    repeat(RETENTION_CHECK_COUNT) {
                        delay(RETENTION_CHECK_MINUTES * 60_000L)
                        if (!active(turn)) {
                            val outcome = withTimeoutOrNull(1_500L) { turn.terminalEvidence() }
                                ?.takeIf { it.isTerminalEvidence() }
                            release(app, value.leaseId, outcome ?: if (value.readback != null)
                                BackgroundTurnPhase.CHECK_STATUS else BackgroundTurnPhase.ENDED)
                            return@launch
                        }
                    }
                    release(app, value.leaseId, BackgroundTurnPhase.WINDOW_ELAPSED)
                }
                true
            }
        }

    private suspend fun active(turn: LiveBackgroundTurn): Boolean = try {
        withTimeoutOrNull(1_500L) { turn.isActive() } == true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { false }

    private fun close(context: Context, value: BackgroundTurnReceipt, phase: BackgroundTurnPhase): Boolean {
        val changed = value.copy(phase = phase, revoked = value.revoked ||
            phase == BackgroundTurnPhase.STOP_REQUESTED || phase == BackgroundTurnPhase.REVOKED)
        val durable = save(context, changed)
        // Even if storage is unavailable, never allow a failed write to retain a live lease.
        current = null
        state.value = changed
        monitor?.cancel()
        timer?.cancel()
        return durable
    }

    private suspend fun release(context: Context, leaseId: String, phase: BackgroundTurnPhase) = mutex.withLock {
        val value = state.value?.takeIf { it.leaseId == leaseId && it.phase == BackgroundTurnPhase.RETAINING }
            ?: return@withLock
        close(context, value, phase)
    }

    fun stop(context: Context, expected: BackgroundTurnReceipt) {
        val app = context.applicationContext
        scope.launch {
            val turn = mutex.withLock {
                val value = state.value?.takeIf { it.authorizes(expected) }
                    ?: return@withLock null
                val captured = current
                if (close(app, value, BackgroundTurnPhase.STOP_REQUESTED)) captured else null
            } ?: return@launch
            // Do not use a shared stop-by-current-chat action. The provider checks the original turn again.
            val sent = try {
                withTimeoutOrNull(12_000L) { turn.requestStop() } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { false }
            val confirmed = if (sent) withTimeoutOrNull(5_000L) {
                var result: BackgroundTurnPhase? = turn.terminalEvidence()?.takeIf { it.isTerminalEvidence() }
                if (result == null) turn.changes.firstOrNull {
                    result = turn.terminalEvidence()?.takeIf { it.isTerminalEvidence() }
                    result != null
                }
                result
            } else null
            mutex.withLock {
                val value = state.value?.takeIf {
                    it.leaseId == expected.leaseId && it.phase == BackgroundTurnPhase.STOP_REQUESTED
                } ?: return@withLock
                val changed = value.copy(phase = confirmed ?: BackgroundTurnPhase.STOP_UNCONFIRMED)
                if (save(app, changed)) state.value = changed
            }
        }
    }

    /** Publish only an observation of the original receipt. An old response cannot overwrite a
     * newer lease, undo Stop, or grant retention authority, even if the native turn is running. */
    suspend fun recordReadback(context: Context, expected: BackgroundTurnReceipt, phase: BackgroundTurnPhase) {
        if (!expected.canReadBack() || !phase.isReadbackEvidence()) return
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val app = context.applicationContext
            mutex.withLock {
                load(app)
                if (state.value != expected || current != null) return@withLock
                val changed = expected.copy(phase = phase)
                if (save(app, changed)) state.value = changed
            }
        }
    }

    fun revoke(context: Context) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                state.value?.takeIf { it.phase == BackgroundTurnPhase.RETAINING }?.let {
                    close(app, it, BackgroundTurnPhase.REVOKED)
                }
            }
        }
    }
}
