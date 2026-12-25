package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import exa.language_server_pb.SlashCommandDefinition
import exa.language_server_pb.SlashCommandType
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
                origin.generation?.let { put("generation", it) }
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
    @Volatile private var selectedScope: Scope? = null
    private var key: Key? = null
    private var fetchedAt = 0L
    private val revision = java.util.concurrent.atomic.AtomicLong()
    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot = _snapshot.asStateFlow()
    private val _commands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val commands = _commands.asStateFlow()

    private fun binding(scope: Scope): Key? {
        if (scope.hubUrl != AuthPreferences.currentHubUrl) return null
        val rpc = if (scope.cascadeId.isBlank()) LocalServerManager.currentAgyHubRpcBinding()
            else LocalServerManager.agyHubRpcBindingForCascade(scope.cascadeId)
        if (LocalServerManager.ownsAgyHub() && rpc == null) return null
        return Key(scope, rpc?.runtimeId, rpc?.hostGeneration, rpc?.generation,
            rpc?.let { LocalServerManager.agyHubAccountRevision(it.runtimeId) }
                ?: LocalServerManager.agyHubPreviewStatus.value.accountRevision,
            AgyAccounts.executionGeneration, AuthPreferences.currentBridgeHttpUrl,
            RustPublicServices.sharedBridgeScope(),
            if (AuthPreferences.isRemoteEndpoint()) "default"
            else app?.let(AgentPersistentStorage::activeProfile) ?: return null)
    }

    internal fun mapDefinition(value: SlashCommandDefinition): SlashCommandItem? {
        val info = value.info ?: return null
        val name = info.name.trim().removePrefix("/")
        if (name.isEmpty() || name.any { it.isWhitespace() || it == '/' || it.isISOControl() }) return null
        val type = when (info.type) {
            SlashCommandType.SLASH_COMMAND_TYPE_SYSTEM -> "command"
            SlashCommandType.SLASH_COMMAND_TYPE_SKILL -> "skill"
            else -> return null
        }
        return SlashCommandItem(name, "/$name", value.description.ifBlank { value.title }, type,
            info.plugin?.name?.takeIf { it.isNotBlank() }, info.definition_path,
            value.arguments.joinToString(" ") { arg ->
                if (arg.required && arg.default_value.isBlank()) "<"+arg.name+">" else "["+arg.name+"]"
            })
    }

    suspend fun getCommands(hubUrl: String = AuthPreferences.currentHubUrl,
                            forceRefresh: Boolean = false, scope: Scope? = null): List<SlashCommandItem> {
        val selected = scope ?: selectedScope?.takeIf { it.hubUrl == hubUrl } ?: Scope(hubUrl)
        require(selected.hubUrl == hubUrl)
        if (selectedScope != selected) {
            selectedScope = selected
            revision.incrementAndGet()
            _snapshot.value = Snapshot(selected)
            _commands.value = emptyList()
        }
        val requestRevision = revision.get()
        return mutex.withLock {
            if (selectedScope != selected || revision.get() != requestRevision) return@withLock emptyList()
            val origin = binding(selected)
            if (origin == null) {
                _snapshot.value = Snapshot(selected)
                _commands.value = emptyList()
                return@withLock emptyList()
            }
            if (!forceRefresh && key == origin &&
                android.os.SystemClock.elapsedRealtime() - fetchedAt < 30_000L) return@withLock _snapshot.value.items
            val native = readRustCatalog(origin) {
                revision.get() == requestRevision && selectedScope == selected && binding(selected) == origin
            }
            // A Hub without GetSlashCommands has not negotiated executable commands.
            // Do not advertise CLI-only built-ins or discovered skills as executable.
            val result = if (native.isSuccess) Snapshot(selected, native.getOrThrow(), Source.NATIVE)
                else Snapshot(selected)
            if (revision.get() != requestRevision || selectedScope != selected || binding(selected) != origin)
                return@withLock emptyList()
            val normalized = result.copy(items = result.items.distinctBy { it.command.lowercase() }.sortedBy { it.name.lowercase() })
            key = origin.takeIf { normalized.source != Source.UNAVAILABLE }
            fetchedAt = android.os.SystemClock.elapsedRealtime()
            _snapshot.value = normalized
            _commands.value = normalized.items
            normalized.items
        }
    }

    suspend fun refresh(hubUrl: String = AuthPreferences.currentHubUrl, scope: Scope? = null): List<SlashCommandItem> =
        getCommands(hubUrl, forceRefresh = true, scope = scope)

    fun getCachedSync(scope: Scope? = null): List<SlashCommandItem> =
        _snapshot.value.takeIf { value -> key != null && (scope == null || value.scope == scope) &&
            value.scope?.let { binding(it) } == key }?.items.orEmpty()

    fun clearCache() {
        revision.incrementAndGet()
        _snapshot.value = Snapshot(selectedScope)
        _commands.value = emptyList()
        key = null
    }
}
