package ai.antigem.data.local

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock

/** Android projection of a native owner. The existing startup gate serializes changes to its binding. */
internal open class RuntimeBindingSlot<B : Any> {
    val startup = RuntimeStartupGate()
    val lock get() = startup.lock
    @Volatile var binding: B? = null
}

/** Shared projection inventory; only the native host starts/stops CLI processes. */
internal class RuntimeBindingInventory<B : Any, I : RuntimeBindingSlot<B>, H : Any>(
    private val create: () -> I,
    private val ownerOf: (B) -> H,
    private val ownerExited: (H) -> Boolean,
    private val runtimeIdOf: (B) -> String,
    private val terminated: (B) -> Boolean,
) {
    private val slots = ConcurrentHashMap<String, I>()
    private val revision = MutableStateFlow(0L)
    val bindingRevision = revision.asStateFlow()
    val values get() = slots.values
    operator fun get(id: String): I? = slots[id]
    fun instance(id: String): I = slots.computeIfAbsent(id) { create() }
    fun changed() { revision.update { it + 1 } }

    fun setBinding(slot: I, binding: B?) {
        slot.binding = binding
        changed()
    }

    fun invalidateOwner(slot: I, owner: H) {
        if (slot.binding?.let(ownerOf) === owner) setBinding(slot, null)
    }

    fun recoveryRuntimeIds(owner: H?): Set<String> =
        values.mapNotNull { it.binding }.filter { !terminated(it) && (owner == null || ownerOf(it) === owner) }
            .mapTo(mutableSetOf(), runtimeIdOf)

    suspend fun retireHostBindings(owner: H?) = coroutineScope {
        values.toList().map { slot ->
            async {
                slot.lock.withLock {
                    val binding = slot.binding ?: return@withLock
                    val host = ownerOf(binding)
                    if (host === owner || ownerExited(host)) setBinding(slot, null)
                }
            }
        }.awaitAll()
        Unit
    }

    suspend fun stopAll(shouldStop: () -> Boolean, cleanupHost: () -> H?, stop: (H) -> Unit) {
        if (!shouldStop()) return
        values.toList().forEach { it.lock.withLock {} }
        if (!shouldStop()) return
        val host = cleanupHost() ?: return
        val previous = values.mapNotNull { slot ->
            slot.binding?.takeIf { ownerOf(it) === host }?.let { slot to it }
        }
        stop(host)
        previous.forEach { (slot, binding) ->
            slot.lock.withLock {
                if (slot.binding === binding) setBinding(slot, null)
            }
        }
    }

    suspend fun stopOne(id: String, shouldStop: () -> Boolean, cleanupHost: () -> H?, stop: (H) -> Unit) {
        val slot = instance(id)
        slot.lock.withLock {
            if (!shouldStop()) return@withLock
            val host = cleanupHost() ?: return@withLock
            stop(host)
            invalidateOwner(slot, host)
        }
    }
}
