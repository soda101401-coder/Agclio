package ai.agclio.rootterminal

import java.util.UUID

/** Companion-owned state machine. The application must not supply the store, driver or consent. */
class RootTerminalLifecycle(
    private val registration: Registration,
    private val store: StateStore,
    private val ownerLock: OwnerLock,
    private val driver: Driver? = null,
    private val authorization: Authorization? = null,
) {
    data class Registration(val instance: UUID, val generation: UUID)
    data class Receipt(val registration: Registration, val boot: UUID, val pid: Int, val processStart: Long, val privateMount: UUID) {
        init { require(pid > 1 && processStart > 0) }
    }

    data class StartRequest(val registration: Registration, val userInitiatedLocally: Boolean)
    fun interface Authorization {
        /** Companion verifies a fresh local approval for the exact registered generation. */
        fun approves(request: StartRequest): Boolean
    }

    sealed interface State {
        data object Idle : State
        data class Starting(val operation: UUID) : State
        data class Running(val receipt: Receipt) : State
        data class Stopping(val operation: UUID, val receipt: Receipt) : State
    }
    data class Snapshot(val registration: Registration, val revision: UUID, val state: State)

    interface StateStore {
        /** Null means unprovisioned/unreadable, never idle. */
        fun load(registration: Registration): Snapshot?
        /** Compare the entire previous snapshot; persist synchronously before returning true. */
        fun compareAndSet(previous: Snapshot, next: Snapshot): Boolean
    }

    /** Exclusive per registered volume in all companion processes, including replacement instances.
     * Hold until the local driver call has returned. An unknown detached outcome still needs attestation. */
    fun interface OwnerLock {
        fun acquire(registration: Registration): AutoCloseable?
    }

    sealed interface Observation {
        /** Positive proof for the exact operation/state, not absence of a process or a record. */
        data class Clean(val target: State) : Observation
        /** The exact prior operation settled; the owned receipt is safe to show and address. */
        data class OwnedRunning(val target: State, val receipt: Receipt) : Observation
        data object Unknown : Observation
    }

    interface Driver {
        /** Return the observed running worker for this exact start operation, never cached readiness. */
        fun start(registration: Registration, operation: UUID): Observation.OwnedRunning
        /** Match the complete receipt against the owned live resources before touching them. */
        fun stop(expected: Receipt, operation: UUID): Observation
        /**
         * Read-only. Match registered generation and pending operation exactly. Clean requires
         * positive ownership evidence and proof of both exit and unmount, not just missing PID.
         */
        fun observe(registration: Registration, state: State): Observation
    }

    sealed interface Result {
        data object Rejected : Result
        data object Unconfirmed : Result
        data class Recorded(val state: State) : Result
    }

    private fun load(): Snapshot? = store.load(registration)?.takeIf { it.registration == registration &&
        when (val s = it.state) {
            is State.Running -> s.receipt.registration == registration
            is State.Stopping -> s.receipt.registration == registration
            else -> true
        }
    }

    private fun transition(from: Snapshot, next: State): Snapshot? {
        val snapshot = Snapshot(registration, UUID.randomUUID(), next)
        return snapshot.takeIf { store.compareAndSet(from, it) }
    }

    /** Local open/start requires current consent. The companion owns cleanup after revocation. */
    fun start(request: StartRequest): Result = serialized { startOwned(request) }

    private fun startOwned(request: StartRequest): Result {
        val owner = driver ?: return Result.Rejected
        if (request.registration != registration || !request.userInitiatedLocally ||
            authorization?.approves(request) != true) return Result.Rejected
        val previous = load() ?: return Result.Rejected
        val current = previous.state
        if (current is State.Running) {
            return if (owner.observe(registration, current) == Observation.OwnedRunning(current, current.receipt)) {
                Result.Recorded(current)
            } else {
                Result.Unconfirmed
            }
        }
        if (current != State.Idle) return Result.Rejected
        val op = UUID.randomUUID()
        val pending = transition(previous, State.Starting(op)) ?: return Result.Rejected
        return operation {
            val observed = owner.start(registration, op)
            val receipt = observed.receipt
            if (observed.target != pending.state || receipt.registration != registration) Result.Unconfirmed
            else finish(pending, State.Running(receipt))
        }
    }

    /** Companion-internal Stop: do not expose this function as an unauthenticated IPC endpoint. */
    fun stop(requested: Registration): Result = serialized { stopOwned(requested) }

    private fun stopOwned(requested: Registration): Result {
        val owner = driver ?: return Result.Rejected
        if (requested != registration) return Result.Rejected
        val previous = load() ?: return Result.Rejected
        val live = previous.state as? State.Running ?: return Result.Rejected
        val op = UUID.randomUUID()
        val pending = transition(previous, State.Stopping(op, live.receipt)) ?: return Result.Rejected
        return operation {
            if (owner.stop(live.receipt, op) == Observation.Clean(pending.state)) finish(pending, State.Idle)
            else Result.Unconfirmed
        }
    }

    /** Explicit observation only; never calls start/stop, even after a timeout or restart. */
    fun reconcile(requested: Registration): Result = serialized { reconcileOwned(requested) }

    private fun reconcileOwned(requested: Registration): Result {
        val owner = driver ?: return Result.Rejected
        if (requested != registration) return Result.Rejected
        val previous = load() ?: return Result.Rejected
        val prior = previous.state
        if (prior == State.Idle) return Result.Recorded(prior)
        return operation {
            when (val observed = owner.observe(registration, prior)) {
                is Observation.Clean -> if (observed.target == prior) finish(previous, State.Idle) else Result.Unconfirmed
                Observation.Unknown -> Result.Unconfirmed
                is Observation.OwnedRunning -> {
                    val receipt = observed.receipt
                    val valid = observed.target == prior && receipt.registration == registration && when (prior) {
                        is State.Running -> prior.receipt == receipt
                        is State.Stopping -> prior.receipt == receipt
                        is State.Starting -> true // Driver confirmed this exact pending operation.
                        State.Idle -> false
                    }
                    if (valid) finish(previous, State.Running(receipt)) else Result.Unconfirmed
                }
            }
        }
    }

    private fun serialized(block: () -> Result): Result = operation {
        ownerLock.acquire(registration)?.use { block() } ?: Result.Rejected
    }

    private fun finish(previous: Snapshot, state: State): Result =
        if (transition(previous, state) != null) Result.Recorded(state) else Result.Unconfirmed

    private inline fun operation(block: () -> Result): Result = try {
        block()
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        Result.Unconfirmed
    } catch (_: Exception) {
        Result.Unconfirmed
    }
}
