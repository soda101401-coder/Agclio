package ai.antigem.ui.chat

import ai.antigem.data.local.LocalHistoryCatalogOwner
import ai.antigem.data.session.HistoryCatalogSlice
import ai.antigem.data.session.ProviderId
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class ColdHistoryProjectionTest {
    private val owner = LocalHistoryCatalogOwner("one", "http://127.0.0.1", "app:linux:ubuntu")
    private fun conv(id: String, agent: AgentKind, title: String = id) =
        Conversation(id=id, sessionId=id, agent=agent, title=title, updatedAt=10)
    private val cold = ColdHistorySnapshot(owner, listOf(conv("codex-old", AgentKind.CODEX), conv("agy-old",AgentKind.AGY)))

    @Test fun coldHistoryShownBeforeProviderReceiptsAndSuccessfulEmptyDeletesOnlyThatProvider() {
        val initial = mergeColdHistory(owner, cold, listOf(
            HistoryCatalogSlice(ProviderId.CODEX, emptyList(), false, true),
            HistoryCatalogSlice(ProviderId.AGY, emptyList(), false, true)))
        assertEquals(setOf("codex-old","agy-old"), initial.map{it.id}.toSet())
        val refreshed = mergeColdHistory(owner, cold, listOf(
            HistoryCatalogSlice(ProviderId.CODEX, emptyList(), true, true),
            HistoryCatalogSlice(ProviderId.AGY, emptyList(), false, true)))
        assertEquals(listOf("agy-old"), refreshed.map{it.id})
    }

    @Test fun realRenameAndUpdatedProviderRowsReplaceColdWithoutDroppingFailedOtherProvider() {
        val live = conv("codex-old",AgentKind.CODEX,"renamed")
        val rows = mergeColdHistory(owner,cold,listOf(
            HistoryCatalogSlice(ProviderId.CODEX,listOf(live),true,true),
            HistoryCatalogSlice(ProviderId.AGY,emptyList(),false,true)))
        assertEquals("renamed", rows.single{it.id=="codex-old"}.title)
        assertEquals("agy-old", rows.single{it.agent==AgentKind.AGY}.id)
    }

    @Test fun wrongProfileRemoteOrDifferentRuntimeNeverConsumesAnotherSnapshot() {
        val slices = listOf(HistoryCatalogSlice(ProviderId.CODEX,emptyList(),false,true))
        assertTrue(mergeColdHistory(owner.copy(profile="two"),cold,slices).isEmpty())
        assertTrue(mergeColdHistory(owner.copy(runtimeId="app:linux:debian"),cold,slices).isEmpty())
        assertTrue(mergeColdHistory(null,cold,slices).isEmpty())
        assertTrue(mergeColdHistory(owner,cold,listOf(HistoryCatalogSlice(ProviderId.CODEX,emptyList(),false,false))).isEmpty())
    }
    @Test fun persistedRowsAreMetadataNotLiveRunsOrOptimisticDrafts() {
        val raw = """{"profile":"one","rows":[{"id":"native","provider":"codex","title":"confirmed","isRunning":true},{"id":"draft","provider":"codex","localOptimistic":true},{"id":"foreign","provider":"retired"}]}"""
        val rows = checkNotNull(decodeColdHistory(owner,raw)).rows
        assertEquals(listOf("native"),rows.map{it.id})
        assertFalse(rows.single().isRunning)
        assertNull(decodeColdHistory(owner.copy(profile="other"),raw))
    }
}
