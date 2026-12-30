package com.agclio.data.session
import com.agclio.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.io.IOException
class SessionRunDirectoryTest {
    private val host=SessionRunHost("A", "epoch1")
    private val hosts=ProviderId.entries.associateWith { host }
    private val native=Conversation(id="same", agent=AgentKind.AGY)
    private val acp=native.copy(acpProvider="different")
    private val codex=native.copy(agent=AgentKind.CODEX)
    private fun run(profile:String, provider:ProviderId, phase:AgentRunPhase, host:SessionRunHost=this.host)=
        ScopedSessionRun(SessionRunOwner(SessionKey(profile, provider, "same"),host),AgentRunSnapshot(conversationId="same",agent=AgentKind.AGY,phase=phase))
    @Test fun sameNativeIdNeverCrossesProvider() {
        val d=SessionRunDirectory("work",hosts,listOf(run("work",ProviderId.AGY,AgentRunPhase.GENERATING),run("work",ProviderId.ACP,AgentRunPhase.WAITING_INPUT),run("work",ProviderId.CODEX,AgentRunPhase.FAILED)))
        assertEquals(AgentRunPhase.GENERATING,d[native]?.phase)
        assertEquals(AgentRunPhase.WAITING_INPUT,d[acp]?.phase)
        assertEquals(AgentRunPhase.FAILED,d[codex]?.phase)
    }
    @Test fun movedProfileAndHostEpochRejectLateObservation() {
        val old=run("work",ProviderId.AGY,AgentRunPhase.WAITING_APPROVAL)
        val profile=SessionRunDirectory("personal",hosts,listOf(old))
        assertNull(profile[native]);assertFalse(profile.isCurrent(old.owner))
        val nextHost=SessionRunHost("A","epoch2")
        val replaced=SessionRunDirectory("work",hosts+(ProviderId.AGY to nextHost),listOf(old,run("work",ProviderId.AGY,AgentRunPhase.IDLE,nextHost)))
        assertNull(replaced[old.owner]);assertEquals(AgentRunPhase.IDLE,replaced[native]?.phase)
    }
    @Test fun disconnectedObservationIsNotLiveAndPreservesRealTerminalReceipt() {
        val running = run("work", ProviderId.AGY, AgentRunPhase.WAITING_APPROVAL).copy(
            revision = 4, bridgeEpoch = 1, snapshot = AgentRunSnapshot(
                conversationId = "same", agent = AgentKind.AGY, phase = AgentRunPhase.WAITING_APPROVAL,
                foregroundActive = true, pendingApprovalCount = 2, allTasksIdle = false, turnId = "turn",
            ))
        val stale = running.withoutLiveTransport()
        assertEquals(AgentRunPhase.RECONNECTING, stale.snapshot.phase)
        assertNull(stale.snapshot.foregroundActive)
        assertNull(stale.snapshot.pendingApprovalCount)
        assertFalse(stale.snapshot.terminalConfirmed)
        val receipt = AgentNativeTerminalReceipt("owner", "turn", AgentRunPhase.COMPLETED)
        val terminal = running.copy(snapshot = running.snapshot.copy(phase = AgentRunPhase.COMPLETED,
            terminalConfirmed = true, nativeTerminalReceipt = receipt)).withoutLiveTransport()
        assertEquals(AgentRunPhase.COMPLETED, terminal.snapshot.phase)
        assertTrue(terminal.snapshot.terminalConfirmed)
        assertEquals(receipt, terminal.snapshot.nativeTerminalReceipt)
        val same = SessionRunDirectory("work", hosts, listOf(running)).withLiveObservations(listOf(stale))
        // Exact same revision from a synchronized focused socket is live
        // even if the independent directory socket has disconnected.
        assertEquals(AgentRunPhase.WAITING_APPROVAL, same[native]?.phase)
        val newer = SessionRunDirectory("work", hosts, listOf(running.copy(revision = 5)))
            .withLiveObservations(listOf(stale))
        assertEquals(AgentRunPhase.WAITING_APPROVAL, newer[native]?.phase)
        val recovered = same.copy().withLiveObservations(listOf(running.copy(revision = 5)))
        assertEquals(AgentRunPhase.WAITING_APPROVAL, recovered[native]?.phase)
        val other = SessionRunDirectory("personal", hosts, listOf(stale))
        assertNull(other[native])
        val newHost = SessionRunDirectory("work", hosts + (ProviderId.AGY to SessionRunHost("A", "epoch2")), listOf(stale))
        assertNull(newHost[native])
    }

    @Test fun newerDisconnectedFocusNeverInventsLiveWork() {
        val focused = run("work", ProviderId.AGY, AgentRunPhase.WAITING_APPROVAL)
            .copy(revision = 8, bridgeEpoch = 1).withoutLiveTransport()
        val directory = run("work", ProviderId.AGY, AgentRunPhase.GENERATING)
            .copy(revision = 7, bridgeEpoch = 1).withoutLiveTransport()
        val merged = SessionRunDirectory("work", hosts, listOf(focused))
            .withLiveObservations(listOf(directory))
        assertEquals(AgentRunPhase.RECONNECTING, merged[native]?.phase)
        // A synchronized new bridge epoch must not be hidden by a stale
        // directory's larger old revision (epochs are not ordered counters).
        val newEpoch = run("work", ProviderId.AGY, AgentRunPhase.IDLE)
            .copy(revision = 1, bridgeEpoch = 2)
        val recovered = SessionRunDirectory("work", hosts, listOf(newEpoch))
            .withLiveObservations(listOf(directory))
        assertEquals(AgentRunPhase.IDLE, recovered[native]?.phase)
    }

    @Test fun disconnectAndRecoveryRetainOnlyThisCollectionLastDirectory() = runTest {
        val first = SessionSnapshot(key = SessionKey("work", ProviderId.AGY, "same"), revision = 1)
        val next = first.copy(revision = 2)
        var subscription = 0
        val upstream = flow {
            if (subscription++ == 0) {
                emit(listOf(first))
                throw IOException("temporary close")
            }
            emit(listOf(next))
        }
        val observations = upstream.recoverRunDirectory { true }.take(3).toList()
        assertEquals(listOf(true, false, true), observations.map { it.liveTransport })
        assertEquals(listOf(1L, 1L, 2L), observations.map { it.rows.single().revision })
        // A new route collection cannot inherit the previous profile/host cache.
        val newRoute = flow<List<SessionSnapshot>> { throw IOException("unauthorized") }
            .recoverRunDirectory { false }.toList()
        assertEquals(listOf(RunDirectoryObservation(emptyList(), false)), newRoute)
    }

    @Test fun healthyDirectoryResetsTheExistingBackoffRatherThanCountingLifetimeDisconnects() = runTest {
        val row = SessionSnapshot(key = SessionKey("work", ProviderId.CODEX, "same"))
        var subscription = 0
        val attempts = mutableListOf<Int>()
        val upstream = flow {
            when (subscription++) {
                0 -> throw IOException("unavailable")
                1, 2 -> { emit(listOf(row)); throw IOException("temporary close") }
                else -> emit(listOf(row))
            }
        }
        upstream.recoverRunDirectory(backoffMs = { attempts += it; 1L }) { true }.toList()
        assertEquals(listOf(0, 0, 0), attempts)
    }

    @Test fun backgroundObservationWinsOverOlderFocusedReceipt() {
        val focused = run("work", ProviderId.AGY, AgentRunPhase.GENERATING).copy(revision=2)
        val terminal = run("work", ProviderId.AGY, AgentRunPhase.IDLE).copy(revision=3)
        val another = run("work",ProviderId.CODEX,AgentRunPhase.GENERATING).copy(revision=4)
        val dir = SessionRunDirectory("work",hosts,listOf(focused))
            .withLiveObservations(listOf(terminal, another))
        assertEquals(AgentRunPhase.IDLE, dir[native]?.phase)
        assertEquals(AgentRunPhase.GENERATING, dir[codex]?.phase)
    }
}
