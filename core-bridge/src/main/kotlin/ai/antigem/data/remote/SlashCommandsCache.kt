package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.withAgyHub
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import exa.language_server_pb.GetSlashCommandsRequest
import exa.language_server_pb.GetAllSkillsRequest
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

    enum class Source { NATIVE, LEGACY, UNAVAILABLE }
    data class Snapshot(val scope: Scope? = null, val items: List<SlashCommandItem> = emptyList(),
                        val source: Source = Source.UNAVAILABLE)
    private data class Key(val scope: Scope, val host: String?, val generation: Long?,
                           val accountRevision: Long, val executionRevision: Long, val bridge: String)
    private val mutex = Mutex()
    @Volatile private var selectedScope: Scope? = null
    private var key: Key? = null
    private var fetchedAt = 0L
    private val revision = java.util.concurrent.atomic.AtomicLong()
    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot = _snapshot.asStateFlow()
    private val _commands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val commands = _commands.asStateFlow()

    // Compatibility suggestions only when the actual RPC reports UNIMPLEMENTED.
    // These are documented CLI commands, not a claim that older Hub versions implement each one.
    val BUILTIN_COMMANDS = listOf(
        SlashCommandItem("goal", "/goal", "Work towards a long-running goal", "command"),
        SlashCommandItem("plan", "/plan", "Plan before making changes", "command"),
        SlashCommandItem("grill-me", "/grill-me", "Clarify design decisions", "command"),
        SlashCommandItem("learn", "/learn", "Save learned behavior", "command"),
        SlashCommandItem("boost", "/boost", "Deep reasoning and verification", "command")
    )

    private fun binding(scope: Scope): Key? {
        if (scope.hubUrl != AuthPreferences.currentHubUrl) return null
        val rpc = LocalServerManager.currentAgyHubRpcBinding()
        if (LocalServerManager.ownsAgyHub() && rpc == null) return null
        return Key(scope, rpc?.hostGeneration, rpc?.generation,
            LocalServerManager.agyHubPreviewStatus.value.accountRevision,
            AgyAccounts.executionGeneration, AuthPreferences.currentBridgeHttpUrl)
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
                if (arg.required) "<"+arg.name+">" else "["+arg.name+"]"
            })
    }

    private fun unsupported(failure: Throwable?): Boolean =
        generateSequence(failure) { it.cause }.take(8).any {
            it is GrpcException && it.grpcStatus == GrpcStatus.UNIMPLEMENTED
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
            val native = withAgyHub(hubUrl) { client ->
                client.GetSlashCommands().execute(GetSlashCommandsRequest(
                    cascade_id = selected.cascadeId,
                    workspace_uris = listOf(selected.workspaceUri).filter { it.isNotBlank() && selected.projectId.isBlank() },
                    project_id = selected.projectId,
                    enable_personal = true
                )).commands.mapNotNull(::mapDefinition)
            }
            val result = when {
                native.isSuccess -> Snapshot(selected, native.getOrThrow(), Source.NATIVE)
                unsupported(native.exceptionOrNull()) -> {
                    // Old Hub: only discovered skills + documented compatibility menu.
                    val legacy = withAgyHub(hubUrl) { client ->
                        client.GetAllSkills().execute(GetAllSkillsRequest()).skills.mapNotNull { spec ->
                            spec.name.trim().takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }?.let { name ->
                                SlashCommandItem(name, "/$name", spec.description, "skill",
                                    spec.plugin_name.takeIf { it.isNotBlank() }, spec.path)
                            }
                        }
                    }
                    if (legacy.isSuccess) Snapshot(selected, legacy.getOrThrow() + BUILTIN_COMMANDS, Source.LEGACY)
                    else Snapshot(selected)
                }
                else -> Snapshot(selected)
            }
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

    fun getCachedSync(): List<SlashCommandItem> =
        _snapshot.value.takeIf { value -> value.scope?.let { binding(it) } == key }?.items.orEmpty()

    fun clearCache() {
        revision.incrementAndGet()
        _snapshot.value = Snapshot(selectedScope)
        _commands.value = emptyList()
        key = null
    }
}
