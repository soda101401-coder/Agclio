package com.agclio.data.agent

import com.agclio.data.session.ProviderId
import com.agclio.data.session.RunDirectoryObservation
import com.agclio.data.session.ScopedSessionRun
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionRunCatalogSnapshot
import com.agclio.data.session.SessionRunDirectory
import com.agclio.data.session.SessionRunHost
import com.agclio.data.session.SessionRunOwner
import com.agclio.data.session.toAgentRunSnapshot
import com.agclio.data.session.toLinkedVoiceOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only captured read-model DTOs cross the worker boundary; never access the live Agent registry here. */
internal suspend fun projectFocusedRunDirectory(
    profile: String,
    hosts: Map<ProviderId, SessionRunHost>,
    focused: List<ScopedSessionRun>,
    catalogs: List<SessionRunCatalogSnapshot>,
): SessionRunDirectory = withContext(Dispatchers.Default) {
    val catalogKeys = catalogs.flatMap { catalog ->
        catalog.conversations.map { SessionKey(catalog.profile, catalog.provider, it.id) }
    }.toSet()
    SessionRunDirectory(profile, hosts, focused, catalogKeys)
}

internal suspend fun RunDirectoryObservation.projectScopedRunRows(host: SessionRunHost): List<ScopedSessionRun> =
    withContext(Dispatchers.Default) {
        rows.map { row ->
            val scoped = ScopedSessionRun(
                SessionRunOwner(row.key, host),
                row.toAgentRunSnapshot(), row.revision, row.bridgeEpoch, row.toLinkedVoiceOperation(),
            )
            if (liveTransport) scoped else scoped.withoutLiveTransport()
        }
    }

/** Grouping and native revision/epoch selection are pure DTO work; keep the existing merge semantics. */
internal suspend fun SessionRunDirectory.mergeProjectedRunRows(rows: List<ScopedSessionRun>): SessionRunDirectory =
    withContext(Dispatchers.Default) { withLiveObservations(rows) }
