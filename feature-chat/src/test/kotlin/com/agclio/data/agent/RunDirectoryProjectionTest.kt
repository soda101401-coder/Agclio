package com.agclio.data.agent

import com.agclio.data.session.ProviderId
import com.agclio.data.session.RunDirectoryObservation
import com.agclio.data.session.RunPhase
import com.agclio.data.session.RunState
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionRunCatalogSnapshot
import com.agclio.data.session.SessionRunHost
import com.agclio.data.session.SessionRunOwner
import com.agclio.data.session.SessionSnapshot
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class RunDirectoryProjectionTest {
    private val host = SessionRunHost("scope", "epoch")
    private val nextHost = SessionRunHost("scope", "next")
    private val key = SessionKey("work", ProviderId.CODEX, "one")
    private val source = SessionSnapshot(
        key, bridgeEpoch = 1, revision = 2,
        runState = RunState(RunPhase.RUNNING, activeTurnId = "turn"),
    )
    private val hosts = mapOf(ProviderId.CODEX to host)

    /** Every traversal of a loaded summary must occur off the owner/caller thread. */
    private fun <T> checkedList(source: List<T>, caller: Thread, reads: AtomicInteger) = object : AbstractList<T>() {
        override val size: Int get() = source.size
        override fun get(index: Int): T {
            assertNotSame("Directory row was projected on the owner thread", caller, Thread.currentThread())
            reads.incrementAndGet()
            return source[index]
        }
    }

    @Test fun loadedDirectoryAndCatalogAreProjectedOffOwnerThread() = runBlocking {
        val ownerThread = Thread.currentThread()
        val reads = AtomicInteger()
        val rows = checkedList(listOf(source), ownerThread, reads)
        val scoped = RunDirectoryObservation(rows, true).projectScopedRunRows(host)
        assertEquals(1, scoped.size)
        assertEquals(SessionRunOwner(key, host), scoped.single().owner)
        assertEquals(AgentRunPhase.GENERATING, scoped.single().snapshot.phase)

        val catalogRows = checkedList(listOf(Conversation(id = "one", agent = AgentKind.CODEX)), ownerThread, reads)
        val focused = projectFocusedRunDirectory(
            "work", hosts, emptyList(), listOf(SessionRunCatalogSnapshot("work", ProviderId.CODEX, catalogRows)),
        )
        assertEquals(setOf(key), focused.catalogKeys)
        val backgroundRows = checkedList(scoped, ownerThread, reads)
        val merged = focused.mergeProjectedRunRows(backgroundRows)
        assertEquals(AgentRunPhase.GENERATING, merged[Conversation(id = "one", agent = AgentKind.CODEX)]?.phase)
        assertTrue(reads.get() >= 3)
    }

    @Test fun workerPreservesDisconnectAndExactOwnerSemantics() = runBlocking {
        val live = RunDirectoryObservation(listOf(source), true).projectScopedRunRows(host).single()
        val disconnected = RunDirectoryObservation(listOf(source), false).projectScopedRunRows(host).single()
        assertFalse(disconnected.liveTransport)
        assertEquals(AgentRunPhase.RECONNECTING, disconnected.snapshot.phase)
        val focused = projectFocusedRunDirectory("work", hosts, listOf(live), emptyList())
        val conversation = Conversation(id = "one", agent = AgentKind.CODEX)
        assertEquals(AgentRunPhase.GENERATING, focused.mergeProjectedRunRows(listOf(disconnected))[conversation]?.phase)

        val newer = source.copy(revision = 3, runState = RunState(RunPhase.IDLE))
        val terminal = RunDirectoryObservation(listOf(newer), true).projectScopedRunRows(host)
        assertEquals(AgentRunPhase.IDLE, focused.mergeProjectedRunRows(terminal)[conversation]?.phase)
        val replaced = projectFocusedRunDirectory("work", mapOf(ProviderId.CODEX to nextHost), emptyList(), emptyList())
        assertNull(replaced.mergeProjectedRunRows(terminal)[conversation])
        val otherProfile = projectFocusedRunDirectory("personal", hosts, emptyList(), emptyList())
        assertNull(otherProfile.mergeProjectedRunRows(terminal)[conversation])
    }
}
