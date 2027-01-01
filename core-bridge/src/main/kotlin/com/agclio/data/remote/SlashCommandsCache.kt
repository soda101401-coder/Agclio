package com.agclio.data.remote

import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Native Hub command discovery. ACP has a separate negotiated command list. */
object SlashCommandsCache {
    data class Scope(
        val hubUrl: String,
        val cascadeId: String = "",
        val workspaceUri: String = "",
        val projectId: String = "",
        val runtimeId: String? = null,
    )

    enum class Source { NATIVE, UNAVAILABLE }
    data class Snapshot(val scope: Scope? = null, val items: List<SlashCommandItem> = emptyList(),
                        val source: Source = Source.UNAVAILABLE)
    private data class Key(val scope: Scope, val runtimeId: String?, val host: String?, val generation: Long?,
                           val accountRevision: Long, val executionRevision: Long, val bridge: String,
                           val bridgeScope: String, val profile: String)
    @Volatile private var app: Context? = null
    internal fun initialize(context: Context) { app = context.applicationContext }

    private suspend fun readRustCatalog(origin: Key, current: () -> Boolean): Result<List<SlashCommandItem>> {
        val client = AgclioSessionClient(baseUrlProvider = { origin.bridge }, requestAuthorizer = { request ->
            check(current()) { "AGY slash catalog scope changed" }
            RustPublicServices.routeSharedBridge(request, origin.bridgeScope, AgclioSessionClient.CAPABILITY)
        })
        val selected = origin.scope
        val draft = selected.cascadeId.isBlank()
        return client.nativeAction(
            SessionKey(origin.profile, ProviderId.AGY, selected.cascadeId.ifBlank { "provider-defaults" }),
            "GetSlashCommands",
            buildJsonObject {
                if (selected.projectId.isNotBlank()) put("projectId", selected.projectId)
                else if (selected.workspaceUri.isNotBlank()) put("workspaceUri", selected.workspaceUri)
                // Rust resolves and verifies the stored native owner for existing sessions.
                if (draft) origin.generation?.let { put("generation", it) }
            },
            mayDispatch = current,
            runtimeId = origin.runtimeId.takeIf { draft },
            prepareHostTransport = false,
        ).mapCatching { payload ->
            check(current()) { "AGY slash catalog scope changed" }
            val rows = (payload as? JsonObject)?.get("catalog") as? JsonArray ?: error("Rust AGY catalog unavailable")
            rows.mapNotNull { row ->
                val item = row as? JsonObject ?: return@mapNotNull null
                fun get(key: String) = (item[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val command = get("command").takeIf(String::isNotBlank) ?: return@mapNotNull null
                SlashCommandItem(get("name"), command, get("description"), get("type"),
                    get("pluginName").takeIf(String::isNotBlank), get("path"), get("argumentHint"))
            }
        }.onFailure { if (it is CancellationException) throw it }
    }
    private val mutex = Mutex()
    private val projection = SlashCatalogProjection<Key>()
    val snapshot = projection.snapshot

    private fun binding(scope: Scope): Key? {
        if (scope.hubUrl != AuthPreferences.currentHubUrl) return null
        // Existing cascades are owned by Rust, not the legacy Android cascade table.
        val runtime = if (AuthPreferences.isRemoteEndpoint()) null else scope.runtimeId
            ?: if (scope.cascadeId.isBlank()) app?.let { com.agclio.data.local.RuntimeEnvironments.current(it).id } else null
        val rpc = runtime?.let { LocalServerManager.currentAgyHubRpcBinding(it) }
        return Key(scope, runtime, rpc?.hostGeneration, rpc?.generation,
            runtime?.let { LocalServerManager.agyHubAccountRevision(it) } ?: 0L,
            AgyAccounts.executionGeneration, AuthPreferences.currentBridgeHttpUrl,
            RustPublicServices.sharedBridgeScope(),
            if (AuthPreferences.isRemoteEndpoint()) "default"
            else app?.let(AgentPersistentStorage::activeProfile) ?: return null)
    }

    suspend fun getCommands(hubUrl: String = AuthPreferences.currentHubUrl,
                            forceRefresh: Boolean = false, scope: Scope? = null): List<SlashCommandItem> {
        val request = projection.select(hubUrl, scope)
        val selected = request.scope
        return mutex.withLock {
            if (!projection.owns(request)) return@withLock emptyList()
            val origin = binding(selected)
            if (origin == null) {
                projection.publish(request, null, Snapshot(selected), android.os.SystemClock.elapsedRealtime())
                return@withLock emptyList()
            }
            if (!forceRefresh) projection.fresh(request, origin, android.os.SystemClock.elapsedRealtime())
                ?.let { return@withLock it }
            val native = readRustCatalog(origin) {
                projection.owns(request) && binding(selected) == origin
            }
            // A Hub without GetSlashCommands has not negotiated executable commands.
            // Do not advertise CLI-only built-ins or discovered skills as executable.
            val result = if (native.isSuccess) Snapshot(selected, native.getOrThrow(), Source.NATIVE)
                else Snapshot(selected)
            if (binding(selected) != origin) return@withLock emptyList()
            val normalized = result.copy(items = result.items.distinctBy { it.command.lowercase() }.sortedBy { it.name.lowercase() })
            projection.publish(request, origin, normalized, android.os.SystemClock.elapsedRealtime()).orEmpty()
        }
    }

    suspend fun refresh(hubUrl: String = AuthPreferences.currentHubUrl, scope: Scope? = null): List<SlashCommandItem> =
        getCommands(hubUrl, forceRefresh = true, scope = scope)

    /** Null is unconfirmed; an empty list is an authoritative native directory. */
    fun getCachedSync(scope: Scope? = null): List<SlashCommandItem>? {
        val observed = snapshot.value.scope?.takeIf { scope == null || scope == it } ?: return null
        val owner = binding(observed) ?: return null
        return projection.cached(observed, owner)
    }

    fun clearCache() = projection.clear()
}

/** The existing UI catalog and its freshness receipt share one publication boundary.
 * No network, provider inspection or suspending work runs under this lock. */
internal class SlashCatalogProjection<Owner : Any> {
    internal data class Request(val scope: SlashCommandsCache.Scope, val revision: Long)
    private data class Receipt<Owner>(val owner: Owner, val fetchedAt: Long)
    private val lock = Any()
    private var revision = 0L
    private var receipt: Receipt<Owner>? = null
    private val state = MutableStateFlow(SlashCommandsCache.Snapshot())
    val snapshot = state.asStateFlow()

    fun select(hubUrl: String, scope: SlashCommandsCache.Scope?): Request = synchronized(lock) {
        val selected = scope ?: state.value.scope?.takeIf { it.hubUrl == hubUrl } ?: SlashCommandsCache.Scope(hubUrl)
        require(selected.hubUrl == hubUrl)
        if (state.value.scope != selected) {
            revision++
            receipt = null
            state.value = SlashCommandsCache.Snapshot(selected)
        }
        Request(selected, revision)
    }

    private fun ownsLocked(request: Request): Boolean =
        request.revision == revision && state.value.scope == request.scope

    fun owns(request: Request): Boolean = synchronized(lock) { ownsLocked(request) }

    fun fresh(request: Request, owner: Owner, now: Long): List<SlashCommandItem>? = synchronized(lock) {
        val observed = receipt
        if (ownsLocked(request) && observed != null && observed.owner == owner &&
            now - observed.fetchedAt in 0L until 30_000L) state.value.items else null
    }

    fun cached(scope: SlashCommandsCache.Scope, owner: Owner): List<SlashCommandItem>? = synchronized(lock) {
        state.value.takeIf { it.scope == scope && receipt?.owner == owner }?.items
    }

    fun publish(request: Request, owner: Owner?, result: SlashCommandsCache.Snapshot, now: Long): List<SlashCommandItem>? =
        synchronized(lock) {
            if (!ownsLocked(request) || result.scope != request.scope) return@synchronized null
            receipt = owner?.takeIf { result.source == SlashCommandsCache.Source.NATIVE }?.let { Receipt(it, now) }
            state.value = result
            result.items
        }

    fun clear() = synchronized(lock) {
        revision++
        receipt = null
        state.value = SlashCommandsCache.Snapshot(state.value.scope)
    }
}
