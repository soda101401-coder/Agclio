package com.agclio.data.webpreview

import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Host-side renderer inventory. Only the authenticated Rust browser transport supplies keys. */
class OwnedWebPreviewRegistry<H : WebPreviewHost>(
    private val createHost: (BrowserSessionOwner, WebPreviewSession) -> H?,
    private val retireHost: (H) -> Unit,
    private val maxEntries: Int = Int.MAX_VALUE,
    private val canEvict: (Entry<H>) -> Boolean = { true },
) {
    class Entry<H : WebPreviewHost>(
        val owner: BrowserSessionOwner,
        val session: WebPreviewSession,
        val host: H,
        internal var lastUsedSeq: Long = 0L,
    )

    private val _entries = MutableStateFlow<List<Entry<H>>>(emptyList())
    val entries = _entries.asStateFlow()
    private var accessSeq: Long = 0L

    // Serialized on the main process renderer thread, not on UI navigation/focus changes.
    fun resolve(owner: BrowserSessionOwner): Entry<H>? {
        val current = _entries.value
        current.firstOrNull { it.owner == owner }?.let { existing ->
            existing.lastUsedSeq = ++accessSeq
            return existing
        }
        val session = WebPreviewSession()
        val host = createHost(owner, session) ?: return null
        // A newly confirmed native generation replaces only the same logical owner.
        // Different profiles, providers, environments and conversations remain independent.
        val obsolete = current.filter { it.owner.sameSession(owner) }
        val entry = Entry(owner, session, host, lastUsedSeq = ++accessSeq)
        session.registerBackgroundHostProvider { host }
        val retained = current.filterNot { it in obsolete }
        val overflow = (retained.size + 1) - maxEntries
        val evicted = if (overflow > 0) {
            retained.filter(canEvict).sortedBy { it.lastUsedSeq }.take(overflow)
        } else {
            emptyList()
        }
        _entries.value = retained.filterNot { it in evicted } + entry
        obsolete.forEach(::retire)
        evicted.forEach(::retire)
        return entry
    }

    /** A passive user view cannot replace another authenticated generation. */
    fun resolveForUser(owner: BrowserSessionOwner): Entry<H>? {
        if (owner.generation.isBlank() || owner.bridgeGeneration.isBlank()) return null
        val current = _entries.value.firstOrNull { it.owner.sameSession(owner) }
        return if (current != null) {
            current.takeIf { it.owner == owner }?.also { it.lastUsedSeq = ++accessSeq }
        } else {
            resolve(owner)
        }
    }

    /** A proven private Rust host exit retires only that bridge instance, not another live host. */
    fun retireBridge(generation: String) {
        val current = _entries.value
        val retired = current.filter { it.owner.bridgeGeneration == generation }
        _entries.value = current.filterNot { it in retired }
        retired.forEach(::retire)
    }

    private fun retire(entry: Entry<H>) {
        entry.session.registerBackgroundHostProvider(null)
        retireHost(entry.host)
    }

    private fun BrowserSessionOwner.sameSession(other: BrowserSessionOwner): Boolean =
        profile == other.profile && provider == other.provider && runtimeId == other.runtimeId &&
            conversationId == other.conversationId
}

/** The other browser product uses a real Rust Run-preview lease, not a UI-selected host. */
internal object LiveDevelopmentPreviewRegistry {
    private val bindings = java.util.concurrent.ConcurrentHashMap<String, Binding>()

    class Binding(
        val target: DesignTarget,
        val bridgeGeneration: String,
        val receipt: com.agclio.data.session.AgclioV2ServicesClient.WebPreviewReceipt,
        val session: WebPreviewSession,
        val host: WebPreviewHost,
        val stillCurrent: () -> Boolean,
        val permitsUrl: (String) -> Boolean,
    ) {
        val active = MutableStateFlow(true)
        fun isCurrent() = active.value && session.isActiveHost(host) && stillCurrent()
        fun owns(owner: BrowserSessionOwner, lease: com.agclio.data.local.RuntimeBridgeHooks.BrowserDevLease): Boolean =
            lease.id == receipt.id && lease.revision == receipt.revision &&
                owner.profile == target.key.profile.removePrefix("shared:") && owner.provider == target.key.provider.wire &&
                owner.runtimeId == target.runtimeId && owner.conversationId == target.key.conversationId &&
                owner.bridgeGeneration == bridgeGeneration && isCurrent()
    }

    fun attach(binding: Binding) {
        check(binding.receipt.active && binding.receipt.revision > 0 && binding.isCurrent())
        bindings.put(binding.receipt.id, binding)?.active?.value = false
    }

    fun detach(binding: Binding) {
        bindings.remove(binding.receipt.id, binding)
        binding.active.value = false
    }

    fun resolve(owner: BrowserSessionOwner, lease: com.agclio.data.local.RuntimeBridgeHooks.BrowserDevLease): Binding? =
        bindings[lease.id]?.takeIf { it.owns(owner, lease) }

    fun retireBridge(generation: String) {
        bindings.values.filter { it.bridgeGeneration == generation }.forEach(::detach)
    }
}
