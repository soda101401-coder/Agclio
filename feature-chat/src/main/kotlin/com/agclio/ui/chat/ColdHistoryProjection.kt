package com.agclio.ui.chat

import com.agclio.data.local.LocalHistoryCatalogOwner
import com.agclio.data.local.currentLocalHistoryCatalogOwner
import com.agclio.data.local.readLocalHistoryCatalog
import com.agclio.data.remote.ConversationCatalogBridgeClient
import com.agclio.data.remote.ConversationCatalogRowDto
import com.agclio.data.remote.ConversationCatalogSnapshotDto
import com.agclio.data.session.HistoryCatalogSlice
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.data.session.toAgentKind
import com.agclio.data.session.toProviderId
import com.agclio.domain.model.Conversation
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

/** Durable Rust-projected metadata only, never a native session/approval/run receipt. */
internal data class ColdHistorySnapshot(val owner: LocalHistoryCatalogOwner, val rows: List<Conversation>)

internal suspend fun loadColdHistory(context: Context, owner: LocalHistoryCatalogOwner): ColdHistorySnapshot? {
    val raw = readLocalHistoryCatalog(context, owner)
    val cached = raw?.let { withContext(Dispatchers.Default) { decodeColdHistory(owner, it) } }
    if (cached != null) return cached
    // The already-running Rust host can bootstrap the same projection from its
    // existing offline index. No Kotlin history parser and no CLI warmup.
    val scope = ConversationCatalogBridgeClient.localStorageScope() ?: return null
    if (withContext(Dispatchers.IO) { currentLocalHistoryCatalogOwner(context) } != owner) return null
    val snapshot = ConversationCatalogBridgeClient.readCold(scope).getOrNull() ?: return null
    if (withContext(Dispatchers.IO) { currentLocalHistoryCatalogOwner(context) } != owner) return null
    return snapshot.asColdHistory(owner)
}

internal fun decodeColdHistory(owner: LocalHistoryCatalogOwner, raw: String): ColdHistorySnapshot? {
    val snapshot = runCatching { SessionRuntimeJson.decodeFromString<ConversationCatalogSnapshotDto>(raw) }
        .getOrNull() ?: return null
    return snapshot.asColdHistory(owner)
}

private fun ConversationCatalogSnapshotDto.asColdHistory(owner: LocalHistoryCatalogOwner): ColdHistorySnapshot? =
    takeIf { it.profile == owner.profile }?.let {
        ColdHistorySnapshot(owner, rows.mapNotNull(ConversationCatalogRowDto::asColdHistoryRow))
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
        pinned = pinned,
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
    val durablePinned = durable.values.flatten()
        .filter { it.pinned }
        .mapTo(HashSet()) { it.toProviderId() to it.id }
    return buildList {
        for (slice in slices) {
            val live = slice.rows.map { row ->
                if (!row.pinned && (row.toProviderId() to row.id) in durablePinned) row.copy(pinned = true)
                else row
            }
            addAll(live)
            if (slice.allowLocalProjection && !slice.confirmed) {
                val liveIds = live.mapTo(HashSet()) { it.id }
                addAll(durable[slice.provider].orEmpty().filterNot { it.id in liveIds })
            }
        }
    }.sortedByDescending { it.updatedAt }.distinctBy { it.toProviderId() to it.id }
}
