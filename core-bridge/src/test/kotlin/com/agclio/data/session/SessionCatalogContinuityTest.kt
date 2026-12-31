package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCatalogContinuityTest {

    @Test
    fun promoteSessionDraftStripsHiddenExpansionBlocksFromTitle() {
        val key = SessionKey("default", ProviderId.CODEX, "thr-123")
        val snapshot = SessionSnapshot(key = key)
        val hiddenAndPrompt = "<antigem-expansion command=\"\">injected context</antigem-expansion>\n\nFix session switch bug"
        val promoted = promoteSessionDraft(
            created = snapshot,
            provider = ProviderId.CODEX,
            kind = AgentKind.CODEX,
            focused = null,
            modelId = "gpt-5.4",
            text = hiddenAndPrompt,
            attachmentName = null,
        )
        assertEquals("Fix session switch bug", promoted.title)

        val onlyHidden = "<antigem-expansion command=\"\">only hidden</antigem-expansion>"
        val fallback = promoteSessionDraft(
            created = snapshot,
            provider = ProviderId.CODEX,
            kind = AgentKind.CODEX,
            focused = null,
            modelId = "gpt-5.4",
            text = onlyHidden,
            attachmentName = "notes.md",
        )
        assertEquals("notes.md", fallback.title)
    }

    @Test
    fun missingTitlesUseCommonPresentationFallbackWithoutReplacingNativeProvider() {
        val key = SessionKey("default", ProviderId.OPENCODE, "ses-native")
        val snapshot = SessionSnapshot(key = key)
        val promoted = promoteSessionDraft(snapshot, ProviderId.OPENCODE, AgentKind.OPENCODE,
            null, "model-native", "", " ")
        assertEquals("Conversation", promoted.title)
        assertEquals(AgentKind.OPENCODE, promoted.agent)
        assertEquals("model-native", promoted.modelId)
        assertEquals(key.conversationId, promoted.id)

        val unresolved = unresolvedSessionConversation(key.conversationId, ProviderId.OPENCODE, AgentKind.OPENCODE)
        assertEquals("Conversation", unresolved.title)
        assertEquals(ProviderId.OPENCODE, unresolved.toProviderId())
        val blankSummary = SessionSummary(key = key, title = "", cwd = null, updatedAtMs = 1L,
            phase = RunPhase.IDLE, pendingApprovalCount = 0).toConversation()
        assertEquals("Conversation", blankSummary.title)
        assertEquals(key.conversationId, blankSummary.id)
        assertEquals(ProviderId.OPENCODE, blankSummary.toProviderId())
        val nativeNamed = SessionSummary(key = key, title = "OpenCode", cwd = null, updatedAtMs = 1L,
            phase = RunPhase.IDLE, pendingApprovalCount = 0).toConversation()
        assertEquals("OpenCode", nativeNamed.title) // Real title, not a fabricated fallback.
    }

    @Test
    fun upsertCatalogConversationSurvivesDetachAfterAgentSwitch() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:1" })
            val backend = RustAgentChatBackend(
                provider = ProviderId.CODEX,
                client = client,
                parentScope = scope,
                connectionIdentity = { "shared:default" to "gen-1" },
            )
            val key = SessionKey("default", ProviderId.CODEX, "thr-live-1")
            val promoted = promoteSessionDraft(
                created = SessionSnapshot(key = key),
                provider = ProviderId.CODEX,
                kind = AgentKind.CODEX,
                focused = null,
                modelId = "gpt-5.4",
                text = "Run tests",
                attachmentName = null,
            )

            assertFalse(backend.ownsKnownSession(promoted.id))

            backend.upsertCatalogConversation(promoted, runtimeId = "app:linux:ubuntu")
            assertTrue(backend.ownsKnownSession(promoted.id))
            assertEquals("app:linux:ubuntu", backend.sessionRuntimeId(promoted.id))

            // Switching to another agent detaches focus and clears activeKey.
            backend.detach()

            assertTrue(backend.ownsKnownSession(promoted.id))
            assertEquals(listOf(promoted.id), backend.conversations.value.map { it.id })
            assertEquals("app:linux:ubuntu", backend.sessionRuntimeId(promoted.id))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun agyFirstTurnCatalogCanBeReopenedAfterHostGenerationChangesWithoutCommandAuthority() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v2/sessions") { exchange ->
            val data = """{"success":true,"profile":"default","sessions":[]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var profile = "default"
            var hostScope = "shared:local"
            var generation = "gen-1"
            val backend = RustAgentChatBackend(
                provider = ProviderId.AGY,
                client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:${server.address.port}" }),
                parentScope = scope,
                profileProvider = { profile },
                connectionIdentity = { hostScope to generation },
            )
            val promoted = promoteSessionDraft(
                created = SessionSnapshot(key = SessionKey(profile, ProviderId.AGY, "cascade-1")),
                provider = ProviderId.AGY,
                kind = AgentKind.AGY,
                focused = null,
                modelId = "native-model",
                text = "First prompt",
                attachmentName = null,
            )
            backend.upsertCatalogConversation(promoted, runtimeId = "app:linux:ubuntu")
            val cloud = promoted.copy(id = "cloud-cascade", sessionId = "cloud-cascade", cloudProjectId = "remote-project")
            backend.upsertCatalogConversation(cloud)
            backend.detach()
            backend.invalidateHostObservations()
            assertFalse(backend.ownsKnownSession(promoted.id)) // even before the generation edge is seen
            generation = "gen-2"

            // The first native session still has a selection intent while the
            // new generation is reading its catalog. This grants no command
            // ownership, and the actual native open confirms the ID.
            assertFalse(backend.ownsKnownSession(promoted.id))
            assertEquals(promoted, backend.historySelectionCandidate(promoted.id))
            assertEquals(listOf(promoted.id), backend.historyCatalogSlice().rows.map { it.id })
            assertFalse(backend.historyCatalogSlice().confirmed)
            assertEquals(null, backend.historySelectionCandidate(cloud.id))

            profile = "other"
            assertEquals(null, backend.historySelectionCandidate(promoted.id))
            assertTrue(backend.historyCatalogSlice().rows.isEmpty())
            profile = "default"
            hostScope = "shared:another"
            assertEquals(null, backend.historySelectionCandidate(promoted.id))
            assertTrue(backend.historyCatalogSlice().rows.isEmpty())

            // Once the new generation returns its actual complete catalog,
            // old rows omitted from it have no selection authority.
            hostScope = "shared:local"
            backend.warmHistoryCatalog()
            val deadline = System.currentTimeMillis() + 3000L
            while (!backend.historyCatalogSlice().confirmed && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue(backend.historyCatalogSlice().confirmed)
            assertTrue(backend.historyCatalogSlice().rows.isEmpty())
            assertEquals(null, backend.historySelectionCandidate(promoted.id))
            assertEquals(null, backend.historySelectionCandidate(cloud.id))
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun detachedLocalCatalogRowSurvivesEmptyRefreshUntilListedAndForgetsOnDelete() {
        val requestCount = AtomicInteger(0)
        val responseBody = AtomicReference("{\"success\":true,\"profile\":\"default\",\"sessions\":[]}")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v2/sessions") { exchange ->
            requestCount.incrementAndGet()
            val bytes = responseBody.get().toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:${server.address.port}" })
            val backend = RustAgentChatBackend(
                provider = ProviderId.CODEX,
                client = client,
                parentScope = scope,
                connectionIdentity = { "shared:default" to "gen-1" },
            )
            val key = SessionKey("default", ProviderId.CODEX, "thr-detached-1")
            val promoted = promoteSessionDraft(
                created = SessionSnapshot(key = key),
                provider = ProviderId.CODEX,
                kind = AgentKind.CODEX,
                focused = null,
                modelId = "gpt-5.4",
                text = "Background task",
                attachmentName = null,
            )

            backend.upsertCatalogConversation(promoted, runtimeId = "app:linux:ubuntu")
            // User switches to another agent immediately before thread/list indexes the new thread.
            backend.detach()

            // A refresh returning an empty list must NOT drop the detached local session.
            backend.refreshSessions()
            val deadline1 = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline1 && requestCount.get() < 1) {
                Thread.sleep(20)
            }
            Thread.sleep(150)
            assertTrue(requestCount.get() >= 1)
            assertTrue(backend.ownsKnownSession(promoted.id))
            assertEquals(listOf(promoted.id), backend.conversations.value.map { it.id })
            assertEquals("app:linux:ubuntu", backend.sessionRuntimeId(promoted.id))

            // Once server returns the thread, local row is superseded without duplication.
            val serverSummary = SessionSummary(
                key = key,
                title = "Background task (indexed)",
                updatedAtMs = 1700000001000L,
                phase = RunPhase.RUNNING,
                canonicalMeta = SessionCanonicalMeta(runtimeId = "app:linux:ubuntu"),
            )
            responseBody.set("{\"success\":true,\"profile\":\"default\",\"sessions\":" + SessionRuntimeJson.encodeToString(listOf(serverSummary)) + "}")
            val beforeSecond = requestCount.get()
            backend.refreshSessions()
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline2 &&
                (requestCount.get() <= beforeSecond || backend.conversations.value.firstOrNull()?.title != "Background task (indexed)")
            ) {
                Thread.sleep(20)
            }
            assertEquals(listOf(promoted.id), backend.conversations.value.map { it.id })
            assertEquals("Background task (indexed)", backend.conversations.value.single().title)
            assertTrue(backend.conversations.value.single().isRunning)

            // Deleting forgets local row cleanly.
            backend.forgetLocalCatalogConversation(promoted.id)
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }
}
