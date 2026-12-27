package ai.antigem.ui.chat

import ai.antigem.data.local.LocalHistoryCatalogOwner
import ai.antigem.data.local.readLocalHistoryCatalog
import ai.antigem.data.remote.ConversationCatalogRowDto
import ai.antigem.data.remote.ConversationCatalogSnapshotDto
import ai.antigem.data.session.HistoryCatalogSlice
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionRuntimeJson
import ai.antigem.data.session.toAgentKind
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.Conversation
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

/** Durable Rust-projected metadata only, never a native session/approval/run receipt. */
internal data class ColdHistorySnapshot(val owner: LocalHistoryCatalogOwner, val rows: List<Conversation>)

internal suspend fun loadColdHistory(context: Context, owner: LocalHistoryCatalogOwner): ColdHistorySnapshot? {
    val raw = readLocalHistoryCatalog(context, owner) ?: return null
    return withContext(Dispatchers.Default) { decodeColdHistory(owner, raw) }
}

internal fun decodeColdHistory(owner: LocalHistoryCatalogOwner, raw: String): ColdHistorySnapshot? {
    val snapshot = runCatching { SessionRuntimeJson.decodeFromString<ConversationCatalogSnapshotDto>(raw) }
        .getOrNull()?.takeIf { it.profile == owner.profile } ?: return null
    return ColdHistorySnapshot(owner, snapshot.rows.mapNotNull(ConversationCatalogRowDto::asColdHistoryRow))
}

private fun ConversationCatalogRowDto.asColdHistoryRow(): Conversation? {
    if (id.isBlank() || localOptimistic) return null
    val providerWire = provider ?: if (!acpProvider.isNullOrBlank() || primaryAgent.startsWith("acp:"))
        ProviderId.ACP.wire else primaryAgent
    val owner = ProviderId.entries.firstOrNull { it.wire == providerWire } ?: return null
    val acp = if (owner == ProviderId.ACP) acpProvider?.takeIf { it.isNotBlank() } ?: "acp" else null
    return Conversation(
        id = id,
        sessionId = id,
        agent = owner.toAgentKind(),
        acpProvider = acp,
        title = title.ifBlank { providerWire },
        summary = preview.takeIf { it.isNotBlank() },
        createdAt = createdAtMs,
        updatedAt = updatedAtMs,
        workspaceUri = workspaceUri,
        workingDirectory = workspaceUri.takeIf { it.isNotBlank() },
        archived = archived,
        parentConversationId = parentConversationId?.takeUnless { it == id },
        subagentRole = subagentRole,
        hideFromConversationList = hideFromConversationList,
        // A stored run indicator is not proof of a live process after APP/host restarts.
        isRunning = false,
    )
}

internal fun mergeColdHistory(
    owner: LocalHistoryCatalogOwner?,
    cold: ColdHistorySnapshot?,
    slices: List<HistoryCatalogSlice>,
): List<Conversation> {
    val durable = cold?.takeIf { owner != null && it.owner == owner }?.rows.orEmpty()
        .groupBy { it.toProviderId() }
    return buildList {
        for (slice in slices) {
            val live = slice.rows
            addAll(live)
            if (slice.allowLocalProjection && !slice.confirmed) {
                val liveIds = live.mapTo(HashSet()) { it.id }
                addAll(durable[slice.provider].orEmpty().filterNot { it.id in liveIds })
            }
        }
    }.sortedByDescending { it.updatedAt }.distinctBy { it.id }
}
