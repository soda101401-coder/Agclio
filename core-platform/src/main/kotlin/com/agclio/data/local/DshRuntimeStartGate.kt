package com.agclio.data.local

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes native start/stop; user intent is owned by LocalAgentLifecycleSignal. */
internal class DshRuntimeStartGate {
    private val mutex = Mutex()

    suspend fun <T> start(
        stillRequested: () -> Boolean = { true },
        operation: suspend () -> T,
    ): T? = mutex.withLock {
        if (!stillRequested()) return@withLock null
        operation()
    }

    suspend fun stop(operation: suspend () -> Unit) = mutex.withLock {
        operation()
    }
}
