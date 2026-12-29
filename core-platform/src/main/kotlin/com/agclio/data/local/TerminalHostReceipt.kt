package com.agclio.data.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The UI snapshot is capped; exact lookup is only on actual state events. */
internal suspend fun awaitTerminalHostReceipt(
    snapshots: Flow<RuntimeHostSnapshot?>,
    generation: String,
    requestId: String,
    timeoutMs: Long,
    inspect: suspend () -> RuntimeHostSession?,
    accepts: (RuntimeHostSession) -> Boolean,
): RuntimeHostSession? = withTimeoutOrNull(timeoutMs) {
    var result: RuntimeHostSession? = null
    snapshots.filterNotNull().first { newest ->
        if (newest.generation != generation) true else {
            val found = newest.sessions.firstOrNull { it.requestId == requestId && it.generation == generation }
                ?: inspect()
            result = found?.takeIf { it.generation == generation && it.requestId == requestId && accepts(it) }
            result != null
        }
    }
    result
}

internal fun RuntimeHostSession?.confirmedTerminalStop(): Boolean =
    this?.phase in setOf(RuntimeHostPhase.EXITED, RuntimeHostPhase.NONZERO, RuntimeHostPhase.CANCELLED, RuntimeHostPhase.FAILED)
