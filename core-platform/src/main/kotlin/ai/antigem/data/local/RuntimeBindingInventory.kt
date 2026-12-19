package ai.antigem.data.local

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Android projection of a native owner. The existing startup gate serializes changes to its binding. */
open class RuntimeBindingSlot<B : Any> internal constructor() {
    internal val startup = RuntimeStartupGate()
    internal val lock get() = startup.lock
    @Volatile internal var binding: B? = null
}

/** Shared projection inventory; only the native host starts/stops CLI processes. */
class RuntimeBindingInventory<B : Any, I : RuntimeBindingSlot<B>, H : Any> internal constructor(
    private val create: () -> I,
    private val ownerOf: (B) -> H,
    private val ownerExited: (H) -> Boolean,
    private val runtimeIdOf: (B) -> String,
    private val terminated: (B) -> Boolean,
) {
    private val slots = ConcurrentHashMap<String, I>()
    private val stopAllLock = Mutex()
    private val revision = MutableStateFlow(0L)
    internal val bindingRevision = revision.asStateFlow()
    internal val values get() = slots.values
    internal operator fun get(id: String): I? = slots[id]
    internal fun instance(id: String): I = slots.computeIfAbsent(id) { create() }
    internal fun changed() { revision.update { it + 1 } }

    internal fun setBinding(slot: I, binding: B?) {
        slot.binding = binding
        changed()
    }

    internal fun invalidateOwner(slot: I, owner: H) {
        if (slot.binding?.let(ownerOf) === owner) setBinding(slot, null)
    }

    internal fun recoveryRuntimeIds(owner: H?): Set<String> =
        values.mapNotNull { it.binding }.filter { !terminated(it) && (owner == null || ownerOf(it) === owner) }
            .mapTo(mutableSetOf(), runtimeIdOf)

    internal suspend fun retireHostBindings(owner: H?) = coroutineScope {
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

    private suspend fun <T> withAllSlotLocks(block: () -> T): T = stopAllLock.withLock {
        val locked = ArrayList<I>()
        try {
            while (true) {
                val missing = slots.entries
                    .sortedBy { it.key }
                    .map { it.value }
                    .filter { slot -> locked.none { it === slot } }
                if (missing.isEmpty()) break
                for (slot in missing) {
                    slot.lock.lock()
                    locked.add(slot)
                }
            }
            block()
        } finally {
            for (i in locked.lastIndex downTo 0) {
                locked[i].lock.unlock()
            }
        }
    }

    internal suspend fun stopAll(shouldStop: () -> Boolean, cleanupHost: () -> H?, stop: (H) -> Unit) {
        if (!shouldStop()) return
        withAllSlotLocks {
            if (!shouldStop()) return@withAllSlotLocks
            val host = cleanupHost() ?: return@withAllSlotLocks
            val previous = values.mapNotNull { slot ->
                slot.binding?.takeIf { ownerOf(it) === host }?.let { slot to it }
            }
            stop(host)
            previous.forEach { (slot, binding) ->
                if (slot.binding === binding) setBinding(slot, null)
            }
        }
    }

    /** Idle eviction targets only captured generations. Never queue behind startup or stop a new owner. */
    internal suspend fun stopIdle(shouldStop: () -> Boolean, cleanupHost: () -> H?, stop: (H, B) -> Boolean) {
        if (!shouldStop()) return
        val host = cleanupHost() ?: return
        val targets = values.mapNotNull { slot ->
            slot.binding?.takeIf { ownerOf(it) === host && !terminated(it) }?.let { slot to it }
        }
        for ((slot, binding) in targets) {
            currentCoroutineContext().ensureActive()
            if (!slot.lock.tryLock()) continue
            try {
                if (!shouldStop() || cleanupHost() !== host || ownerExited(host)) return
                if (slot.binding !== binding || terminated(binding)) continue
                if (stop(host, binding) && slot.binding === binding) setBinding(slot, null)
            } finally {
                slot.lock.unlock()
            }
        }
    }

    internal suspend fun stopOne(id: String, shouldStop: () -> Boolean, cleanupHost: () -> H?, stop: (H) -> Unit) {
        val slot = instance(id)
        slot.lock.withLock {
            if (!shouldStop()) return@withLock
            val host = cleanupHost() ?: return@withLock
            stop(host)
            invalidateOwner(slot, host)
        }
    }

    companion object {
        private val _activeAgentWork = MutableStateFlow(false)
        /** True while any foreground or background agent turn, stream, or pending approval is active. */
        val activeAgentWork: StateFlow<Boolean> = _activeAgentWork.asStateFlow()

        private val _pendingApprovalsActive = MutableStateFlow(false)
        /** True while any agent backend has pending tool approvals, permissions, or interactive forms. */
        val pendingApprovalsActive: StateFlow<Boolean> = _pendingApprovalsActive.asStateFlow()

        private val _openCodePtyActive = MutableStateFlow(false)
        /** True while an OpenCode native PTY session is explicitly marked active. */
        val openCodePtyActive: StateFlow<Boolean> = _openCodePtyActive.asStateFlow()

        private val activeWorkSources = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun setActiveAgentWork(active: Boolean) {
            setActiveAgentWork("default", active)
        }

        fun setActiveAgentWork(source: String, active: Boolean) {
            if (active) activeWorkSources.add(source) else activeWorkSources.remove(source)
            _activeAgentWork.value = activeWorkSources.isNotEmpty()
        }

        fun setPendingApprovalsActive(active: Boolean) {
            _pendingApprovalsActive.value = active
        }

        fun setOpenCodePtyActive(active: Boolean) {
            _openCodePtyActive.value = active
        }

        /** True when an attached OpenCode native PTY (external non-hosted terminal transport) is live. */
        fun hasActiveOpenCodePty(): Boolean =
            _openCodePtyActive.value || LocalTerminalManager.sessions.value.any {
                !it.isExited.value && it.externalEmulator && !it.serviceOwned
            }

        /** True whenever active agent turns, pending approvals, or live OpenCode PTYs must block daemon eviction. */
        fun isEvictionProtected(): Boolean =
            _activeAgentWork.value || _pendingApprovalsActive.value || hasActiveOpenCodePty()
    }
}
