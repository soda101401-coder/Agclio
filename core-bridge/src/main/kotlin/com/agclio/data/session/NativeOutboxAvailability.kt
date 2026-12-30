package com.agclio.data.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest

/**
 * The durable outbox admission reads the runtime HOME/filesystem identity. It is not
 * a render-time getter: observe exact native binding changes rather than text deltas.
 * A send still performs the original admission again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <Host> observeNativeOutboxAvailable(
    snapshots: Flow<SessionSnapshot?>,
    hostChanges: Flow<Host>,
    sessionKey: SessionKey,
    verify: () -> Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): Flow<Boolean> = snapshots.map { snapshot ->
    snapshot?.takeIf { it.key == sessionKey }
        ?.let { Triple(it.key, it.bridgeEpoch, it.canonicalMeta.runtimeId) }
}.distinctUntilChanged()
    .combine(hostChanges) { owner, _ -> owner }
    .mapLatest { owner -> owner?.third?.isNotBlank() == true && verify() }
    .flowOn(dispatcher)
    .distinctUntilChanged()
