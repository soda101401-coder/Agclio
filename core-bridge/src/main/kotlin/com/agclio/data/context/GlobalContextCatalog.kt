package com.agclio.data.context

import android.content.Context
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.ContextFrequency
import com.agclio.data.session.GlobalContextEntryDto
import com.agclio.data.session.GlobalContextsResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import com.agclio.domain.util.sha256Hex

internal data class NativeContextCatalog(
    val profile: String,
    val identity: String,
    val visible: List<GlobalContext.Entry>,
    val pending: List<ContextCatalogEdit>,
)

internal data class ContextCatalogEdit(val id: String, val entry: GlobalContext.Entry?, val stamp: String = java.util.UUID.randomUUID().toString())
internal data class ContextCatalogSnapshot(val confirmed: List<GlobalContext.Entry> = emptyList(), val pending: List<ContextCatalogEdit> = emptyList()) {
    fun stage(edit: ContextCatalogEdit) = copy(pending = pending.filterNot { it.id == edit.id } + edit)
    fun acknowledge(edit: ContextCatalogEdit, rows: List<GlobalContext.Entry>) =
        copy(confirmed = rows, pending = pending.filterNot { it.stamp == edit.stamp })
    fun visible(): List<GlobalContext.Entry> = pending.fold(confirmed) { rows, edit ->
        val index = rows.indexOfFirst { it.id == edit.id }
        if (edit.entry == null) rows.filterNot { it.id == edit.id }
        else if (index < 0) rows + edit.entry
        else rows.toMutableList().apply { set(index, edit.entry) }
    }
}

/** Old Android delivery metadata can be reused only for the exact already-confirmed record.
 * It is not catalog import: the Rust row and all of its content remain authoritative. */
internal fun legacyNativeOnly(row: GlobalContextEntryDto, legacy: List<GlobalContext.Entry>): Boolean =
    row.nativeOnly ?: (legacy.singleOrNull {
        it.id == row.id && it.title == row.title && it.text == row.content &&
            it.enabled == row.enabled && it.frequency == row.frequency
    }?.nativeOnly == true)

internal fun canRenderRemoteCatalog(catalogProfile: String, requestProfile: String?, capabilityConfirmed: Boolean): Boolean =
    capabilityConfirmed && catalogProfile == requestProfile

/** The Rust catalog owns acknowledged entries; the Android disk keeps a scoped projection and explicit unsent edits. */
internal object GlobalContextCatalog {
    private data class Owner(val key: String, val profile: String, val url: String, val remote: Boolean)
    private data class Target(val owner: Owner, val scope: String)


    @Volatile private var app: Context? = null
    @Volatile private var remoteProfile = "default"
    private val processIdentity = java.util.UUID.randomUUID().toString()
    private val lock = Any()
    private val operations = Mutex()
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val projection = MutableStateFlow<List<GlobalContext.Entry>>(emptyList())
    private val catalogs = mutableMapOf<Owner, ContextCatalogSnapshot>()

    fun init(context: Context) {
        app = context.applicationContext
        worker.launch { entries() }
    }

    private fun currentOwner(): Owner? {
        val context = app ?: return null
        val remote = AuthPreferences.isRemoteEndpoint()
        val profile = if (remote) remoteProfile else AgentPersistentStorage.activeProfile(context)
        val url = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        // Never persist raw credentials. The existing media namespace includes remote authentication identity.
        // Local global contexts are profile-level, independent of the selected Linux executor.
        val identity = if (remote) {
            if (AuthPreferences.currentRemoteTunnel) {
                // An SSH tunnel's loopback port is not a durable remote-account identity.
                // Keep its confirmed projection and edits isolated to this connection.
                "tunnel:$processIdentity:${RustPublicServices.sharedBridgeScope()}"
            } else RustPublicServices.mediaCacheScope()
        } else "local:$url"
        val key = sha256Hex("$identity\n$profile")
        return Owner(key, profile, url, remote)
    }

    fun deliveryIdentity(): String? = currentOwner()?.key

    private fun target(): Target? = currentOwner()?.let { Target(it, RustPublicServices.sharedBridgeScope()) }
    private fun current(target: Target): Boolean =
        currentOwner() == target.owner && RustPublicServices.sharedBridgeScope() == target.scope

    private fun prefs() = app?.getSharedPreferences("global_context_projection", Context.MODE_PRIVATE)

    private fun GlobalContext.Entry.encode(): JSONObject = JSONObject()
        .put("id", id).put("title", title).put("text", text).put("enabled", enabled)
        .put("nativeOnly", nativeOnly).put("frequency", frequency.name)

    private fun JSONObject.entry(): GlobalContext.Entry {
        val frequency = ContextFrequency.valueOf(getString("frequency"))
        return GlobalContext.Entry(getString("id"), getString("title"), getString("text"),
            getBoolean("enabled"), frequency == ContextFrequency.EVERY_TURN, getBoolean("nativeOnly"), frequency)
    }

    private fun load(owner: Owner): ContextCatalogSnapshot = catalogs.getOrPut(owner) {
        runCatching {
            val root = JSONObject(prefs()?.getString(owner.key, null) ?: "{}")
            val confirmed = root.optJSONArray("confirmed") ?: JSONArray()
            val pending = root.optJSONArray("pending") ?: JSONArray()
            ContextCatalogSnapshot(
                (0 until confirmed.length()).map { confirmed.getJSONObject(it).entry() },
                (0 until pending.length()).map {
                    val value = pending.getJSONObject(it)
                    ContextCatalogEdit(value.getString("id"), value.optJSONObject("entry")?.entry(), value.getString("stamp"))
                },
            )
        }.getOrDefault(ContextCatalogSnapshot())
    }

    private fun save(owner: Owner, catalog: ContextCatalogSnapshot) {
        catalogs[owner] = catalog
        val confirmed = JSONArray().apply { catalog.confirmed.forEach { put(it.encode()) } }
        val pending = JSONArray().apply { catalog.pending.forEach { edit ->
            put(JSONObject().put("id", edit.id).put("stamp", edit.stamp).put("entry", edit.entry?.encode() ?: JSONObject.NULL))
        } }
        prefs()?.edit()?.putString(owner.key, JSONObject().put("confirmed", confirmed).put("pending", pending).toString())?.apply()
        if (currentOwner() == owner) projection.value = catalog.visible()
    }

    fun entries(): StateFlow<List<GlobalContext.Entry>> = synchronized(lock) {
        projection.value = currentOwner()?.let { load(it).visible() }.orEmpty()
        projection
    }

    /** Snapshot the explicit unsent UI edits together with their confirmed owner.
     * Native delivery reads the persisted catalog; only these pending intents
     * need to cross the send, rather than a second rendered prompt. */
    fun nativeDelivery(remoteRequestProfile: String? = null): NativeContextCatalog? = synchronized(lock) {
        val owner = currentOwner() ?: return@synchronized null
        if (owner.remote && !canRenderRemoteCatalog(owner.profile, remoteRequestProfile,
                RustPublicServices.hasSharedBridgeCapability(GlobalContext.COMPOSER_CONTEXT_CAPABILITY))) {
            return@synchronized null
        }
        val catalog = load(owner)
        NativeContextCatalog(owner.profile, owner.key, catalog.visible(), catalog.pending)
    }

    // An old server may still require the rendered App catalog. Never render a
    // cached projection belonging to a different profile or remote identity.
    fun ownsRemoteProjection(requestProfile: String): Boolean = synchronized(lock) {
        currentOwner()?.let { it.remote && it.profile == requestProfile } == true
    }

    fun edit(id: String, entry: GlobalContext.Entry?) {
        val captured = synchronized(lock) {
            val owner = currentOwner() ?: return
            val catalog = load(owner)
            save(owner, catalog.stage(ContextCatalogEdit(id, entry)))
            target()?.takeIf { it.owner == owner }
        } ?: return
        worker.launch { synchronize(captured) }
    }

    suspend fun refresh(profile: String) {
        val captured = synchronized(lock) {
            if (AuthPreferences.isRemoteEndpoint()) remoteProfile = profile
            entries()
            target()
        } ?: return
        synchronize(captured)
    }

    private fun Target.client(): AgclioV2ServicesClient = AgclioV2ServicesClient(
        baseUrlProvider = { owner.url },
        requestAuthorizer = { request ->
            check(current(this)) { "Global context owner changed" }
            RustPublicServices.routeSharedBridge(request, scope, AgclioSessionClient.CAPABILITY).also { routed ->
                check(current(this)) { "Global context owner changed" }
                if (!owner.remote) {
                    check(routed.header(AgclioV2ServicesClient.PROFILE_HEADER)?.removePrefix("shared:") == owner.profile) {
                        "Global context profile changed"
                    }
                }
            }
        },
    )

    private fun readLegacyDelivery(): List<GlobalContext.Entry> = runCatching {
        // Read-only compatibility for exact records returned by Rust. Never write or upload this old unscoped file.
        val raw = app?.getSharedPreferences("global_context", Context.MODE_PRIVATE)?.getString("entries", null)
        val list = JSONArray(raw ?: "[]")
        (0 until list.length()).mapNotNull { i ->
            val row = list.getJSONObject(i)
            val id = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val frequency = when (row.optString("frequency").lowercase()) {
                "manual" -> ContextFrequency.MANUAL
                "every_turn" -> ContextFrequency.EVERY_TURN
                "first_turn" -> ContextFrequency.FIRST_TURN
                else -> if (row.optBoolean("everyMessage")) ContextFrequency.EVERY_TURN else ContextFrequency.FIRST_TURN
            }
            GlobalContext.Entry(id, row.optString("title"), row.optString("text"), row.optBoolean("enabled", true),
                frequency == ContextFrequency.EVERY_TURN, row.optBoolean("nativeOnly"), frequency)
        }
    }.getOrDefault(emptyList())

    private fun GlobalContextsResponse.confirmed(target: Target): List<GlobalContext.Entry> {
        check(success && profile == target.owner.profile && current(target)) { "Global context receipt owner changed" }
        val legacy = if (target.owner.remote || entries.none { it.nativeOnly == null }) emptyList() else readLegacyDelivery()
        return entries.map { dto ->
            GlobalContext.Entry(dto.id, dto.title, dto.content, dto.enabled,
                dto.frequency == ContextFrequency.EVERY_TURN, legacyNativeOnly(dto, legacy), dto.frequency)
        }
    }

    private suspend fun synchronize(target: Target) {
        try {
            operations.withLock {
                if (!current(target) || (!target.owner.remote && LocalServerManager.rustHostStatus.value !is LocalServerStatus.Running)) return
                val client = target.client()
                // A successful empty catalog is authoritative. Old unscoped preferences are never uploaded.
                val confirmed = client.getGlobalContexts(target.owner.profile).getOrThrow().confirmed(target)
                synchronized(lock) {
                    if (!current(target)) return
                    save(target.owner, load(target.owner).copy(confirmed = confirmed))
                }
                while (current(target)) {
                    val edit = synchronized(lock) { load(target.owner).pending.firstOrNull() } ?: return
                    val response = if (edit.entry == null) client.deleteGlobalContext(edit.id, target.owner.profile)
                    else client.upsertGlobalContext(edit.entry.let { row ->
                        GlobalContextEntryDto(row.id, row.title, row.text, row.enabled, row.frequency,
                            System.currentTimeMillis(), row.nativeOnly)
                    }, target.owner.profile)
                    val receipt = response.getOrThrow()
                    val rows = receipt.confirmed(target)
                    check(if (edit.entry == null) receipt.entries.none { it.id == edit.id } else
                        receipt.entries.any { row -> row.id == edit.id && row.title == edit.entry.title &&
                            row.content == edit.entry.text && row.enabled == edit.entry.enabled &&
                            row.frequency == edit.entry.frequency && row.nativeOnly == edit.entry.nativeOnly }) {
                        "Rust did not acknowledge the exact context edit"
                    }
                    synchronized(lock) {
                        if (!current(target)) return
                        val latest = load(target.owner)
                        save(target.owner, latest.acknowledge(edit, rows))
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Unacknowledged individual edits remain pending for the next real bridge refresh; never replace a catalog.
            android.util.Log.w("GlobalContextCatalog", "Context synchronization did not finish", failure)
        }
    }
}
