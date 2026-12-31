package com.agclio.data.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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


// One cold directory presence check at a time. New binding requests replace
// the pending request, so rapid room changes cannot queue repeated disk scans.
// The caller's owning scope handles results, never the disk worker.
internal class NativeOutboxPresenceProbe<T : Any>(
    private val scope: CoroutineScope,
    private val scan: suspend () -> Boolean,
    private val onPresent: (T) -> Unit,
) {
    private class Request<T>(val owner: T)
    private var pending: Request<T>? = null
    private var job: Job? = null

    fun request(owner: T) {
        if (pending?.owner == owner && job?.isActive == true) return
        pending = Request(owner)
        if (job?.isActive == true) return
        job = scope.launch {
            while (true) {
                val captured = pending ?: break
                val present = scan()
                if (pending !== captured) continue
                pending = null
                if (present) onPresent(captured.owner)
            }
        }
    }

    // Let blocking IO finish; its result may no longer initialize an outbox
    // for the previous focus. The next request joins the same single runner.
    fun clear() { pending = null }
}
