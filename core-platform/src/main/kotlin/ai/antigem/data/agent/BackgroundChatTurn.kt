package ai.antigem.data.agent

import android.content.Context
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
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
)

enum class BackgroundTurnPhase { RETAINING, CHECK_STATUS, STOP_REQUESTED, ENDED, WINDOW_ELAPSED }

internal fun BackgroundTurnPhase.afterProcessLoss(): BackgroundTurnPhase =
    if (this == BackgroundTurnPhase.RETAINING) BackgroundTurnPhase.CHECK_STATUS else this

data class BackgroundTurnReceipt(
    val chat: String,
    val leaseId: String,
    val owner: String,
    val phase: BackgroundTurnPhase,
) {
    internal fun authorizes(expected: BackgroundTurnReceipt): Boolean =
        this == expected && phase == BackgroundTurnPhase.RETAINING
}

/** One bounded retention lease. The journal never contains prompt, path, model key or account material.
 * Restoring the journal after process loss cannot reauthorize work; provider reconciliation is read-only. */
object BackgroundChatTurn {
    const val WINDOW_MINUTES = 10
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
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("local_background_turn_receipt", Context.MODE_PRIVATE)
    private fun save(context: Context, value: BackgroundTurnReceipt): Boolean =
        prefs(context).edit().putString("receipt", listOf(value.chat, value.leaseId, value.owner, value.phase.name)
            .joinToString(":")).commit()

    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        val parts = prefs(context).getString("receipt", null)?.split(':') ?: return
        if (parts.size != 4 || parts[0].length != 64 || parts[2].length != 64) return
        val old = BackgroundTurnPhase.entries.firstOrNull { it.name == parts[3] } ?: return
        val phase = old.afterProcessLoss()
        val value = BackgroundTurnReceipt(parts[0], parts[1], parts[2], phase)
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
                if (current != null || turn.fingerprint.length != 64 ||
                    !active(turn) || ensureForeground?.invoke(app) != true || !active(turn)) return@withLock false
                val value = BackgroundTurnReceipt(chatKey(app, conversationId), UUID.randomUUID().toString(),
                    turn.fingerprint, BackgroundTurnPhase.RETAINING)
                if (!save(app, value)) return@withLock false
                current = turn
                state.value = value
                monitor = scope.launch {
                    turn.changes.collect {
                        if (!active(turn)) {
                            // End of the in-process lease is not proof of remote completion.
                            release(app, value.leaseId, BackgroundTurnPhase.ENDED)
                        }
                    }
                }
                timer = scope.launch {
                    delay(WINDOW_MINUTES * 60_000L)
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
        val changed = value.copy(phase = phase)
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
                close(app, value, BackgroundTurnPhase.STOP_REQUESTED)
                captured
            } ?: return@launch
            // Do not use a shared stop-by-current-chat action. The provider checks the original turn again.
            try {
                withTimeoutOrNull(8_000L) { turn.requestStop() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // STOP_REQUESTED is intentionally not a claim that the native process stopped.
            }
        }
    }

    fun revoke(context: Context) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                state.value?.takeIf { it.phase == BackgroundTurnPhase.RETAINING }?.let {
                    close(app, it, BackgroundTurnPhase.CHECK_STATUS)
                }
            }
        }
    }
}
