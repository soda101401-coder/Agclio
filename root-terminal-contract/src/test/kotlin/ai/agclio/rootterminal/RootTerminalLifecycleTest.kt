package ai.agclio.rootterminal

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CancellationException
import ai.agclio.rootterminal.RootTerminalLifecycle.*

class RootTerminalLifecycleTest {
    private val reg = Registration(UUID.randomUUID(), UUID.randomUUID())
    private val fresh = StartRequest(reg, true)
    private val receipt = Receipt(reg, UUID.randomUUID(), 29, 771L, UUID.randomUUID())
    private class Store(var snap: Snapshot?) : StateStore {
        override fun load(registration: Registration) = snap
        override fun compareAndSet(previous: Snapshot, next: Snapshot): Boolean {
            if (previous != snap) return false
            snap = next
            return true
        }
    }
    private val store = Store(Snapshot(reg, UUID.randomUUID(), State.Idle))
    private var approved = true
    private val ownerBusy = java.util.concurrent.atomic.AtomicBoolean()
    private val ownerLock = OwnerLock {
        if (!ownerBusy.compareAndSet(false, true)) null else AutoCloseable { ownerBusy.set(false) }
    }
    private var checkDuringStart: (() -> Unit)? = null
    private var stopProvesExactPending = false
    private var cancelStart = false
    private var returnDifferentStart = false
    private var observed: Observation = Observation.Unknown
    private var starts = 0
    private var stops = 0
    private var observes = 0
    private val driver = object : Driver {
        override fun start(registration: Registration, operation: UUID): Observation.OwnedRunning {
            assertEquals(State.Starting(operation), store.snap?.state)
            starts++
            checkDuringStart?.invoke()
            if (cancelStart) throw CancellationException()
            val returnedOp = if (returnDifferentStart)
                UUID(operation.mostSignificantBits, operation.leastSignificantBits xor 1L)
            else operation
            return Observation.OwnedRunning(State.Starting(returnedOp), receipt)
        }
        override fun stop(expected: Receipt, operation: UUID): Observation {
            assertEquals(receipt, expected)
            assertEquals(State.Stopping(operation, receipt), store.snap?.state)
            stops++
            return if (stopProvesExactPending) Observation.Clean(State.Stopping(operation, receipt)) else observed
        }
        override fun observe(registration: Registration, state: State): Observation {
            observes++
            return observed
        }
    }
    private fun instance() = RootTerminalLifecycle(reg, store, ownerLock, driver, Authorization { approved })

    @Test fun unprovisionedOrStaleCannotStart() {
        val subject = instance()
        assertEquals(Result.Rejected, subject.start(fresh.copy(userInitiatedLocally = false)))
        assertEquals(Result.Rejected, subject.start(fresh.copy(registration = reg.copy(generation = UUID.randomUUID()))))
        store.snap = null
        assertEquals(Result.Rejected, subject.start(fresh))
        assertEquals(0, starts)
    }

    @Test fun cancelledStartSurvivesReinstantiationAndOnlyObservationReconciles() {
        cancelStart = true
        assertThrows(CancellationException::class.java) { instance().start(fresh) }
        val restarted = instance()
        assertTrue(store.snap?.state is State.Starting)
        assertEquals(Result.Rejected, restarted.start(fresh))
        assertEquals(Result.Rejected, restarted.stop(reg))
        assertEquals(Result.Unconfirmed, restarted.reconcile(reg))
        observed = Observation.Clean(State.Starting(UUID.randomUUID()))
        assertEquals(Result.Unconfirmed, restarted.reconcile(reg))
        observed = Observation.Clean(checkNotNull(store.snap).state)
        assertEquals(Result.Recorded(State.Idle), restarted.reconcile(reg))
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertEquals(3, observes)
    }

    @Test fun revocationBlocksStartsButOwnedCleanupRemainsPossible() {
        assertEquals(Result.Recorded(State.Running(receipt)), instance().start(fresh))
        approved = false
        stopProvesExactPending = true
        assertEquals(Result.Recorded(State.Idle), instance().stop(reg))
        assertEquals(Result.Rejected, instance().start(fresh))
        assertEquals(1, stops)
    }

    @Test fun sameRegistrationWithDifferentStartOperationCannotPublishRunning() {
        returnDifferentStart = true
        assertEquals(Result.Unconfirmed, instance().start(fresh))
        val pending = checkNotNull(store.snap).state
        assertTrue(pending is State.Starting)
        assertEquals(Result.Rejected, instance().start(fresh))
        assertEquals(Result.Rejected, instance().stop(reg))
        observed = Observation.OwnedRunning(pending, receipt)
        assertEquals(Result.Recorded(State.Running(receipt)), instance().reconcile(reg))
        assertEquals(1, starts)
        assertEquals(0, stops)
    }

    @Test fun secondOwnerCannotReconcileBeforeTheDriverReceivesPendingStart() {
        checkDuringStart = {
            assertEquals(Result.Rejected, instance().reconcile(reg))
            assertEquals(Result.Rejected, instance().start(fresh))
            assertEquals(0, observes)
        }
        assertEquals(Result.Recorded(State.Running(receipt)), instance().start(fresh))
        assertEquals(1, starts)
    }

    @Test fun missingDriverNeverDispatches() {
        val unconfigured = RootTerminalLifecycle(reg, store, ownerLock, authorization = Authorization { true })
        assertEquals(Result.Rejected, unconfigured.start(fresh))
        assertEquals(Result.Rejected, unconfigured.stop(reg))
        assertEquals(State.Idle, store.snap?.state)
    }

    @Test fun restartedStopRejectsAlteredProcessOrMountEvidence() {
        instance().start(fresh)
        assertEquals(Result.Unconfirmed, instance().stop(reg))
        val restarted = instance()
        for (wrong in listOf(receipt.copy(processStart = 123), receipt.copy(privateMount = UUID.randomUUID()),
            receipt.copy(boot = UUID.randomUUID()), receipt.copy(pid = 32))) {
            observed = Observation.OwnedRunning(checkNotNull(store.snap).state, wrong)
            assertEquals(Result.Unconfirmed, restarted.reconcile(reg))
            assertEquals(Result.Rejected, restarted.stop(reg))
            assertEquals(Result.Rejected, restarted.start(fresh))
        }
        observed = Observation.OwnedRunning(checkNotNull(store.snap).state, receipt)
        assertEquals(Result.Recorded(State.Running(receipt)), restarted.reconcile(reg))
        assertEquals(1, stops)
    }

    @Test fun approvedClickReusesExactlyTheExistingLiveTerminalWithoutStartingAgain() {
        val running = State.Running(receipt)
        assertEquals(Result.Recorded(running), instance().start(fresh))
        val before = store.snap
        observed = Observation.OwnedRunning(running, receipt)
        assertEquals(Result.Recorded(running), instance().start(fresh))
        assertEquals(before, store.snap)
        assertEquals(1, starts)
        assertEquals(1, observes)
        assertEquals(0, stops)
    }

    @Test fun secondClickCannotReuseAnUnverifiedOrDifferentTerminal() {
        val running = State.Running(receipt)
        assertEquals(Result.Recorded(running), instance().start(fresh))
        val before = store.snap
        for (invalid in listOf(Observation.Unknown, Observation.Clean(running),
            Observation.OwnedRunning(running, receipt.copy(processStart = receipt.processStart + 1)),
            Observation.OwnedRunning(running, receipt.copy(privateMount = UUID.randomUUID())),
            Observation.OwnedRunning(running, receipt.copy(boot = UUID.randomUUID())),
            Observation.OwnedRunning(State.Starting(UUID.randomUUID()), receipt))) {
            observed = invalid
            assertEquals(Result.Unconfirmed, instance().start(fresh))
            assertEquals(before, store.snap)
        }
        assertEquals(1, starts)
        assertEquals(6, observes)
        assertEquals(0, stops)
    }

    @Test fun expiredConsentOrNonlocalRequestCannotReuseAnExistingTerminal() {
        val running = State.Running(receipt)
        instance().start(fresh)
        observed = Observation.OwnedRunning(running, receipt)
        assertEquals(Result.Rejected, instance().start(fresh.copy(userInitiatedLocally = false)))
        approved = false
        assertEquals(Result.Rejected, instance().start(fresh))
        assertEquals(0, observes)
        assertEquals(1, starts)
    }
}
