package com.agclio.ui.chat

import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** The command catalog needs the native route, not the streaming transcript or usage. */
internal data class AgySlashOwnerSignal(
    val key: SessionKey,
    val bridgeEpoch: Long,
    val runtimeId: String?,
    // A positive revision makes a missing runtime authoritative (see sessionRuntimeId).
    val authoritative: Boolean,
)

internal fun observeAgySlashOwnerChanges(snapshots: Flow<SessionSnapshot?>): Flow<AgySlashOwnerSignal?> =
    snapshots.map { snapshot ->
        snapshot?.let {
            AgySlashOwnerSignal(it.key, it.bridgeEpoch, it.canonicalMeta.runtimeId, it.revision > 0L)
        }
    }.distinctUntilChanged()
