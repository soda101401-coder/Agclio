package com.agclio.data.webpreview

import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Host-side renderer inventory. Only the authenticated Rust browser transport supplies keys. */
class OwnedWebPreviewRegistry<H : WebPreviewHost>(
    private val createHost: (BrowserSessionOwner, WebPreviewSession) -> H?,
    private val retireHost: (H) -> Unit,
) {
    class Entry<H : WebPreviewHost>(
        val owner: BrowserSessionOwner,
        val session: WebPreviewSession,
        val host: H,
    )

    private val _entries = MutableStateFlow<List<Entry<H>>>(emptyList())
    val entries = _entries.asStateFlow()

    // Serialized on the main process renderer thread, not on UI navigation/focus changes.
    fun resolve(owner: BrowserSessionOwner): Entry<H>? {
        val current = _entries.value
        current.firstOrNull { it.owner == owner }?.let { return it }
        val session = WebPreviewSession()
        val host = createHost(owner, session) ?: return null
        // A newly confirmed native generation replaces only the same logical owner.
        // Different profiles, providers, environments and conversations remain independent.
        val obsolete = current.filter { it.owner.sameSession(owner) }
        val entry = Entry(owner, session, host)
        session.registerBackgroundHostProvider { host }
        _entries.value = current.filterNot { it in obsolete } + entry
        obsolete.forEach(::retire)
        return entry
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
