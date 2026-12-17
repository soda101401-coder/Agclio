package ai.antigem.data.agent.team

import android.app.Application
import ai.antigem.data.agent.acp.AcpTeamAdapter
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.localTeamEvents
import ai.antigem.data.local.localTeamHosts
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class TeamRuntimeBinding(
    val runtime: RuntimeEnvironment,
    val workspace: String,
    val cwd: String,
    val profile: String,
    val isLive: () -> Boolean,
)

internal interface NativeTeamChild {
    val id: String
    suspend fun run(prompt: String, update: suspend (TeamSessionStatus) -> Unit): NativeTeamOutcome
    suspend fun message(text: String, mode: TeamDeliveryMode): Boolean
    suspend fun cancel(): Boolean
}

internal data class NativeTeamOutcome(val status: TeamSessionStatus, val summary: String = "")

internal interface NativeTeamProvider {
    val kinds: Set<AgentKind>
    suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile>
    suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild
}

/** One App-owned dispatcher and orchestration registry, regardless of native protocol. */
class NativeTeamRuntime private constructor(private val app: Application) : TeamProfileDirectory, TeamSessionDriver {
    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = MutableStateFlow<RustLocalBridge.Session?>(null)
    private val aliases = ConcurrentHashMap<String, String>()
    private val roots = ConcurrentHashMap<String, Root>()
    private val rootLifecycleMutex = Mutex()
    private val children = ConcurrentHashMap<String, Child>()
    private val providers = listOf<NativeTeamProvider>(AcpTeamAdapter(app))
    fun hasEnabledMemberKind(enabled: Set<AgentKind>): Boolean = providers.any { provider -> provider.kinds.any { it in enabled } }

    private val attemptJournal = TeamAttemptJournal(app.noBackupFilesDir)
    val attemptReceiptChanges = attemptJournal.changes
    private val orchestrator = TeamOrchestrator(this, this, journal = attemptJournal)
    fun receiptScope(conversation: Conversation): String? {
        if (AuthPreferences.isRemoteEndpoint() || conversation.readOnly || conversation.isCloud || conversation.paseo) return null
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return null
        return teamReceiptScope(AgentPersistentStorage.activeProfile(app), RuntimeEnvironments.current(app).id,
            workspace, conversation.id)
    }

    fun receiptBelongsTo(node: TeamSessionNode, scope: String?): Boolean =
        scope != null && node.receiptScope == scope

    suspend fun recoveredAttempts(scope: String): List<TeamAttemptReceipt> = withContext(Dispatchers.IO) {
        attemptJournal.read(scope)
    }
    val sessions = orchestrator.sessions
    val statusFeedReady = ready.map { it != null }
        .stateIn(jobScope, SharingStarted.Eagerly, ready.value != null)

    internal data class Enrollment(
        val actor: String,
        val host: RustLocalBridge.Session,
        val endpoint: RustPublicServices.TeamMcpEndpoint,
    )

    private class Root(
        val enrollment: Enrollment,
        val binding: TeamRuntimeBinding,
        val bindingEpoch: String,
        val canDispatch: () -> Boolean,
        val deliver: suspend (String, TeamDeliveryMode) -> Boolean,
    )

    private data class Child(val rootId: String, val native: NativeTeamChild)
    private val tokens = SecureRandom()

    init {
        jobScope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                for ((id, root) in roots.entries) {
                    if (root.enrollment.host !== host) retireRoot(id, root)
                }
                if (host == null) return@collectLatest
                while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                    try {
                        RustPublicServices.localTeamEvents(host).collect { event ->
                            when (event.optString("type")) {
                                "connected" -> ready.value = host
                                "team_mcp_request" -> launch { respond(host, event) }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* reconnect; never repeat old events */ }
                    finally { ready.compareAndSet(host, null) }
                    delay(500)
                }
            }
        }
    }

    private suspend fun respond(host: RustLocalBridge.Session, event: JSONObject) {
        val requestId = event.optString("request_id").takeIf { it.isNotBlank() } ?: return
        val sessionId = aliases[event.optString("caller_session_id")]
        val root = sessionId?.let(::rootFor)
        val args = event.optJSONObject("arguments")?.let { Json.parseToJsonElement(it.toString()) as? JsonObject }
            ?: JsonObject(emptyMap())
        val tool = event.optString("tool")
        val response = if (root != null && root.enrollment.host === host && root.binding.live() && sessionId != null) {
            try {
                if (tool in setOf("create_child_agent", "send_to_agent") && !root.canDispatch()) {
                    TeamToolResult(false, "Team dispatch requires an active execution turn with verified write permissions.")
                } else orchestrator.handleMcpToolCall(sessionId, tool, args, root.bindingEpoch)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { TeamToolResult(false, "Native team operation failed.") }
        } else TeamToolResult(false, "Team session or runtime is unavailable.")
        RustPublicServices.respondTeamMcpRequest(app, requestId, response.ok, response.text,
            response.structured?.let { JSONObject(it.toString()) }, expectedHost = host)
    }

    internal suspend fun enroll(host: RustLocalBridge.Session): Enrollment? {
        if (AuthPreferences.isRemoteEndpoint() || "mcp-team" !in host.capabilities) return null
        withTimeoutOrNull(3_000) { ready.first { it === host } } ?: return null
        val actor = UUID.randomUUID().toString()
        val token = ByteArray(32).also(tokens::nextBytes).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        val endpoint = RustPublicServices.localTeamMcpEndpoint(app, actor, token, expectedHost = host) ?: return null
        if (!RustPublicServices.registerTeamMcpToken(app, actor, token, depth = 0, allowSpawn = true, expectedHost = host)) return null
        return Enrollment(actor, host, endpoint)
    }

    internal suspend fun revoke(enrollment: Enrollment) {
        aliases.remove(enrollment.actor)
        RustPublicServices.revokeTeamMcpToken(app, enrollment.actor, expectedHost = enrollment.host)
    }

    internal suspend fun registerRoot(
        id: String,
        kind: AgentKind,
        model: String,
        title: String,
        enrollment: Enrollment,
        binding: TeamRuntimeBinding,
        canDispatch: () -> Boolean,
        deliver: suspend (String, TeamDeliveryMode) -> Boolean,
    ) = rootLifecycleMutex.withLock {
        check(binding.live() && ready.value === enrollment.host) { "Team runtime changed during native setup" }
        val bindingEpoch = UUID.randomUUID().toString()
        check(roots.putIfAbsent(id, Root(enrollment, binding, bindingEpoch, canDispatch, deliver)) == null) { "Team root already registered" }
        orchestrator.registerRootSession(id, kind, model, title,
            receiptScope = teamReceiptScope(binding.profile, binding.runtime.id, binding.workspace, id),
            bindingEpoch = bindingEpoch)
        aliases[enrollment.actor] = id
    }

    fun stopRoot(id: String) {
        val root = roots[id] ?: return
        jobScope.launch { retireRoot(id, root, hostExited = false) }
    }

    internal fun retireUnavailableBindings() {
        if (roots.isEmpty()) return
        jobScope.launch {
            for ((id, root) in roots.entries) {
                if (!root.binding.live()) retireRoot(id, root, hostExited = !root.enrollment.host.isAlive)
            }
        }
    }

    private suspend fun retireRoot(id: String, root: Root, hostExited: Boolean = true) =
        rootLifecycleMutex.withLock {
            // A delayed shutdown cannot take down a replacement binding for the same chat.
            if (!roots.remove(id, root)) return@withLock
            try {
                revoke(root.enrollment)
                for ((childId, child) in children.entries) {
                    if (child.rootId == id && child.native.cancel() && !hostExited) {
                        orchestrator.markChildPhase(childId, TeamSessionStatus.CANCEL_REQUESTED)
                    }
                }
            } finally {
                // This is only in-memory retirement; it must complete even if the host event collector is replaced.
                withContext(NonCancellable) {
                    children.entries.removeIf { it.value.rootId == id }
                    orchestrator.closeRoot(id, includeChildren = hostExited)
                }
            }
        }

    suspend fun cancelChild(rootId: String, childId: String): Boolean = withContext(Dispatchers.IO) {
        val root = roots[rootId]?.takeIf { it.binding.live() } ?: return@withContext false
        orchestrator.handleMcpToolCall(rootId, "cancel_agent",
            Json.parseToJsonElement(JSONObject().put("target_session_id", childId).toString()) as JsonObject,
            root.bindingEpoch).ok
    }

    private fun rootFor(sessionId: String): Root? = roots[sessionId] ?: children[sessionId]?.let { roots[it.rootId] }
    private fun TeamRuntimeBinding.live(): Boolean = isLive() && !AuthPreferences.isRemoteEndpoint() &&
        AgentPersistentStorage.activeProfile(app) == profile

    // An App/runtime-bound caller is required to enumerate anything.
    override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> = emptyList()
    override suspend fun forSession(sessionId: String, provider: AgentKind?): List<TeamMemberProfile> {
        val binding = rootFor(sessionId)?.binding?.takeIf { it.live() } ?: return emptyList()
        val live = providers.filter { provider == null || provider in it.kinds }.flatMap { it.profiles(binding, provider) }
        if (live.isEmpty() || !binding.live()) return emptyList()
        val managed = try {
            AgentTeamRepository.forProfile(binding.profile, app).listProfiles(provider)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (rootFor(sessionId)?.binding !== binding || !binding.live()) return emptyList()
        // Only offer roles backed by the same verified session adapter. Never shadow a native profile.
        return live + managed.mapNotNull { role ->
            if (live.any { it.id == role.id }) return@mapNotNull null
            val matching = live.filter { it.available && it.agentKind == role.agentKind }
            val launch = if (role.agentKind == AgentKind.OPENCODE && role.modelId.isBlank()) matching.singleOrNull()
                else matching.firstOrNull { role.modelId.isBlank() || it.modelId == role.modelId }
            launch?.let {
                if (role.agentKind == AgentKind.OPENCODE) role.copy(modelId = it.modelId) else role
            }
        }
    }

    override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession {
        val parent = roots[request.rootSessionId]?.takeIf {
            it.bindingEpoch == request.bindingEpoch && it.binding.live() && it.canDispatch()
        }
            ?: error("Team runtime unavailable")
        val adapter = providers.singleOrNull { request.profile.agentKind in it.kinds } ?: error("Native provider unavailable")
        val binding = parent.binding.let { pinned ->
            TeamRuntimeBinding(pinned.runtime, pinned.workspace, pinned.cwd, pinned.profile) {
                roots[request.rootSessionId] === parent && pinned.live()
            }
        }
        val native = adapter.prepare(binding, request)
        check(binding.isLive()) { "Team runtime unavailable" }
        val child = Child(request.rootSessionId, native)
        return TeamSpawnedSession(native.id, initialStatus = TeamSessionStatus.PENDING, start = {
            jobScope.launch {
                val started = rootLifecycleMutex.withLock {
                    binding.isLive() && children.putIfAbsent(native.id, child) == null
                }
                if (!started) {
                    orchestrator.markChildNotStarted(native.id, request.attemptId)
                    return@launch
                }
                try {
                    val finished = try {
                        native.run(request.prompt) { orchestrator.markChildPhase(native.id, it, request.attemptId) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        NativeTeamOutcome(TeamSessionStatus.FAILED)
                    }
                    orchestrator.onChildTurnFinished(native.id, finished.status, finished.summary, request.attemptId)
                } finally {
                    children.remove(native.id, child)
                }
            }
        })
    }

    override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean {
        val binding = rootFor(sessionId)?.binding?.takeIf { it.live() } ?: return false
        return roots[sessionId]?.takeIf { it.binding === binding }?.deliver?.invoke(message, mode)
            ?: children[sessionId]?.native?.message(message, mode) ?: false
    }

    override suspend fun deliverResult(sessionId: String, message: String, bindingEpoch: String?): Boolean =
        rootLifecycleMutex.withLock {
            val root = rootFor(sessionId)?.takeIf { it.bindingEpoch == bindingEpoch && it.binding.live() }
                ?: return@withLock false
            if (roots[sessionId] === root) root.deliver(message, TeamDeliveryMode.QUEUE)
            else children[sessionId]?.native?.message(message, TeamDeliveryMode.QUEUE) ?: false
        }

    override suspend fun cancelSession(sessionId: String, reason: String?): Boolean =
        children[sessionId]?.native?.cancel() ?: false

    companion object {
        @Volatile private var instance: NativeTeamRuntime? = null
        fun get(app: Application): NativeTeamRuntime = instance ?: synchronized(this) {
            instance ?: NativeTeamRuntime(app).also { instance = it }
        }
    }
}

internal fun teamWorkspace(conversation: Conversation): String? =
    conversation.workingDirectory?.takeIf { it.isNotBlank() }
        ?: conversation.workspaceUri.removePrefix("file://").takeIf { it.isNotBlank() }
