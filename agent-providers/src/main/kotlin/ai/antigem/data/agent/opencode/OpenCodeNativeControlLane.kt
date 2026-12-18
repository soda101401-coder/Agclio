package ai.antigem.data.agent.opencode

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serialize a native control mutation, including the lookup and resulting readback. */
internal class OpenCodeNativeControlLane {
    private val mutex = Mutex()
    var modelRevision = 0L
        private set

    suspend fun run(model: Boolean = false, block: suspend () -> Unit) {
        mutex.withLock {
            if (model) modelRevision++
            try { block() } finally { if (model) modelRevision++ }
        }
    }

    // Preserve the odd/even write marker while invalidating snapshots older than a native event.
    fun onNativeModelChange() { modelRevision += 2 }
    fun allowsModelRead(revision: Long): Boolean = revision % 2L == 0L && revision == modelRevision
}
