package ai.antigem.ui.drawer

import ai.antigem.data.session.SessionRunDirectory
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HistoryDrawerPreparedProjectionTest {
    private val owner = HistoryDrawerOwner("profile-a", emptyMap())
    private fun chat(id: String, agent: AgentKind, updated: Long, folder: String = "") =
        Conversation(id = id, sessionId = id, title = id, agent = agent, updatedAt = updated, workspaceUri = folder)
    private val input = listOf(
        chat("codex", AgentKind.CODEX, 9, "/projects/a").copy(pinned = true),
        chat("codex-child", AgentKind.CODEX, 8, "/projects/a").copy(parentConversationId = "codex"),
        chat("agy", AgentKind.AGY, 7, "/projects/b"),
        chat("archive", AgentKind.CODEX, 6).copy(archived = true),
        chat("archive-child", AgentKind.CODEX, 5).copy(parentConversationId = "archive"),
        chat("hidden", AgentKind.CODEX, 4).copy(hideFromConversationList = true),
    )
    private fun route(agent: String? = null, query: String = "", projects: Boolean = false, archived: Boolean = false) =
        HistoryDrawerRoute(owner, agent, query, projects, archived)

    private fun render(route: HistoryDrawerRoute, source: List<Conversation> = input,
                       groupOrder: List<String> = emptyList(), chatOrder: Map<String, List<String>> = emptyMap()): HistoryDrawerRenderPage {
        val catalog = buildHistoryDrawerCatalog(source, emptySet(), setOf(AgentKind.CODEX, AgentKind.AGY), emptyList(), route.archived)
        val filter = catalog.filters.firstOrNull { it?.key == route.agentKey }
        return buildHistoryDrawerRenderPage(
            route, catalog, filter, null, null, SessionRunDirectory(), emptySet(), emptySet(),
            true, emptyMap(), groupOrder, chatOrder,
        )
    }

    @Test fun actualPreparedCatalogueAndSectionsRunOnWorkerAndPreserveVisibility() = runBlocking {
        val caller = Thread.currentThread()
        val (snapshot, worker) = prepareHistoryDrawerProjection { render(route("CODEX")) to Thread.currentThread() }
        assertNotEquals(caller, worker)
        assertEquals(listOf("codex", "codex-child"), snapshot.page.filtered.map { it.id })
        assertEquals(listOf("codex"), snapshot.page.topLevelChats.map { it.id })
        assertEquals(listOf("codex-child"), snapshot.page.subagentsByParent.getValue("codex").map { it.id })
        assertEquals(listOf("codex"), snapshot.agentSections.flatMap { it.visibleTree }.map { it.conv.id })
        assertEquals(setOf("archive", "archive-child"), render(route("CODEX", archived = true)).page.filtered.map { it.id }.toSet())
        assertTrue(render(route("CODEX", query = "child")).agentSections.isEmpty())
    }

    @Test fun samePresentationRetainsLastConfirmedButOtherProfileModelViewArchiveAndSearchNeverReuse() {
        val first = render(route("CODEX"))
        assertSame(first, matchingHistoryDrawerPage(first.route, null, first, null))
        assertNull(matchingHistoryDrawerPage(route("AGY"), null, first, null))
        assertNull(matchingHistoryDrawerPage(route("CODEX", "new query"), null, first, null))
        assertNull(matchingHistoryDrawerPage(route("CODEX", projects = true), null, first, null))
        assertNull(matchingHistoryDrawerPage(route("CODEX", archived = true), null, first, null))
        assertNull(matchingHistoryDrawerPage(first.route.copy(owner = owner.copy(profile = "profile-b")), null, first, null))
        val next = render(first.route, input + chat("codex-new", AgentKind.CODEX, 11))
        assertSame(next, matchingHistoryDrawerPage(first.route, next, first, null))
    }

    @Test fun sameRouteProjectOrderingSurvivesChangedTimestamps() {
        val initial = render(route(projects = true))
        val newer = input.map { if (it.id == "agy") it.copy(updatedAt = 100) else it }
        val result = render(initial.route, newer, initial.page.grouped.keys.toList(),
            initial.page.grouped.mapValues { (_, chats) -> chats.map { it.id } })
        assertEquals(initial.page.grouped.keys.toList(), result.page.grouped.keys.toList())
        assertTrue(result.agentSections.isEmpty())
    }

    @Test fun cancelledOldWorkerCannotPublishIntoNewRoute() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finishOld = CountDownLatch(1)
        var published: HistoryDrawerRenderPage? = null
        val old = launch {
            val snapshot = prepareHistoryDrawerProjection {
                started.complete(Unit)
                check(finishOld.await(5, TimeUnit.SECONDS))
                render(route("CODEX"))
            }
            published = snapshot
        }
        try {
            started.await()
            old.cancel()
            val next = async { prepareHistoryDrawerProjection { render(route("AGY")) } }.await()
            published = next
        } finally {
            finishOld.countDown()
            old.cancelAndJoin()
        }
        assertEquals("AGY", published?.route?.agentKey)
        assertFalse(published?.page?.filtered.orEmpty().any { it.agent == AgentKind.CODEX })
    }
}
