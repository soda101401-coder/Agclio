package ai.antigem.data.session

import android.content.Context
import ai.antigem.data.local.*
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Proxy
import java.util.concurrent.TimeUnit

class ComparisonRequestFailure(val status: Int, message: String) : IllegalStateException(message)

/** Thin scoped transport; never infers success or sends a native task outside the Rust comparison endpoint. */
class WorkspaceComparisonsClient private constructor(
    private val context: Context,
    private val runtime: RuntimeEnvironment,
    private val remote: Boolean,
    private val scope: String,
    private val base: String,
    val profile: String,
    private val generation: String?,
    private val gitScope: String,
    private val selected: () -> Boolean,
) {
    val runtimeId: String? get() = if (remote) null else runtime.id

    companion object {
        private const val CAPABILITY = "workspace-comparisons-v1"
        private val http by lazy {
            SharedHttpClient.root.newBuilder().proxy(Proxy.NO_PROXY).connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(240, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        }

        suspend fun open(context: Context, runtime: RuntimeEnvironment, selected: () -> Boolean): WorkspaceComparisonsClient {
            val app = context.applicationContext
            val remote = AuthPreferences.isRemoteEndpoint()
            val profile = if (remote) "default" else AgentPersistentStorage.activeProfile(app)
            val scope = RustPublicServices.sharedBridgeScope()
            val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
            val gitScope = RustPublicServices.gitConnectionScope(runtime.id)
            check(selected()) { "Workspace selection changed" }
            if (!remote) LocalServerManager.prepareLocalChatHost(app)
            val generation = if (remote) null else LocalServerManager.rustHostConnection().generation
            return WorkspaceComparisonsClient(app, runtime, remote, scope, base, profile, generation, gitScope, selected)
                .also { it.requireCurrent(); check(RustPublicServices.hasSharedBridgeCapability(CAPABILITY)) { "Comparison capability unavailable" } }
        }
    }

    fun isCurrent(): Boolean = selected() && remote == AuthPreferences.isRemoteEndpoint() &&
        base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
        scope == RustPublicServices.sharedBridgeScope() &&
        gitScope == RustPublicServices.gitConnectionScope(runtime.id) &&
        (remote || profile == AgentPersistentStorage.activeProfile(context) &&
            RuntimeEnvironments.byId(context, runtime.id)?.identity == runtime.identity &&
            generation != null && generation == LocalServerManager.rustHostConnection().generation)

    private fun requireCurrent() { check(isCurrent()) { "Workspace comparison connection changed; reopen and refresh" } }

    private val sessionClient = AgclioSessionClient(
        baseUrlProvider = { base },
        requestAuthorizer = { request ->
            requireCurrent()
            RustPublicServices.routeSharedBridge(request, scope, AgclioSessionClient.CAPABILITY).also { requireCurrent() }
        },
    )

    private val headers: Map<String, String> get() =
        runtimeId?.let { mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to it) }.orEmpty()

    private suspend fun request(id: String, operation: String, fields: JsonObject = buildJsonObject {}): JsonObject =
        withContext(Dispatchers.IO) {
            requireCurrent()
            val body = buildJsonObject {
                fields.forEach { (key, value) -> put(key, value) }
                put("comparisonId", id)
                put("operation", operation)
                put("profile", profile)
                runtimeId?.let { put("runtimeId", it) }
            }
            val req = Request.Builder().url("$base/api/v2/workspaces/comparisons")
                .header(AgclioV2ServicesClient.PROFILE_HEADER, profile)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            val routed = RustPublicServices.routeSharedBridge(req, scope, CAPABILITY)
            requireCurrent()
            http.newCall(routed).execute().use { response ->
                val raw = SessionRuntimeJson.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                if (!response.isSuccessful || raw["success"]?.jsonPrimitive?.booleanOrNull != true) {
                    throw ComparisonRequestFailure(response.code, (raw["error"] as? JsonPrimitive)?.contentOrNull ?: "Comparison HTTP ${response.code}")
                }
                requireCurrent()
                raw.getValue("comparison").jsonObject
            }
        }

    suspend fun capabilities(): ComparisonCapabilities =
        SessionRuntimeJson.decodeFromJsonElement(request("capabilities", "capabilities"))

    private suspend fun record(id: String, op: String, fields: JsonObject = buildJsonObject {}): WorkspaceComparison =
        SessionRuntimeJson.decodeFromJsonElement<WorkspaceComparison>(request(id, op, fields)).also {
            check(it.id == id && it.profile == profile && it.runtimeId == runtimeId && it.alternatives.size == 2) { "Comparison receipt scope changed" }
            requireCurrent()
        }

    suspend fun prepare(id: String, plan: ComparisonPlan): WorkspaceComparison =
        record(id, "prepare", SessionRuntimeJson.encodeToJsonElement(ComparisonPlan.serializer(), plan).jsonObject)
    suspend fun get(id: String): WorkspaceComparison = record(id, "get")
    suspend fun bind(id: String, slot: Int, key: SessionKey): WorkspaceComparison {
        check(key.profile == profile)
        return record(id, "bind", buildJsonObject { put("slot", slot); put("provider", key.provider.wire); put("conversationId", key.conversationId) })
    }
    suspend fun dispatch(id: String, slot: Int): WorkspaceComparison =
        record(id, "dispatch", buildJsonObject { put("slot", slot) })
    suspend fun verify(id: String, slot: Int, requestId: String): WorkspaceComparison =
        record(id, "verify", buildJsonObject { put("slot", slot); put("requestId", requestId); put("confirm", true) })
    suspend fun select(id: String, slot: Int): WorkspaceComparison =
        record(id, "select", buildJsonObject { put("slot", slot) })

    suspend fun providers(): List<ProviderId> =
        sessionClient.providerCapabilities(profile, extraHeaders = headers).getOrThrow().map { it.provider }
            .filter { it != ProviderId.PASEO }.distinct().also { requireCurrent() }

    suspend fun models(provider: ProviderId, path: String): List<Pair<String, String>> {
        val options = sessionClient.providerControls(profile, provider, runtimeId = runtimeId, cwd = path, allowWake = false)
            .getOrThrow().catalog.configOptions
        requireCurrent()
        return options.filter { it.category.equals("model", true) || it.id.equals("model", true) }
            .flatMap { it.choices }.mapNotNull { choice ->
                when (choice) {
                    is JsonPrimitive -> choice.contentOrNull?.let { it to it }
                    is JsonObject -> listOf("value", "id", "modelId").firstNotNullOfOrNull { key ->
                        (choice[key] as? JsonPrimitive)?.contentOrNull
                    }?.let { id -> id to ((choice["label"] as? JsonPrimitive)?.contentOrNull ?: id) }
                    else -> null
                }
            }.distinctBy { it.first }
    }

    suspend fun acpProviders(): List<Pair<String, String>> {
        val client = AgclioV2ServicesClient(baseUrlProvider = { base }, requestAuthorizer = { req ->
            requireCurrent()
            RustPublicServices.routeSharedBridge(req, scope, AgclioSessionClient.CAPABILITY).also { requireCurrent() }
        })
        return client.discoverAcpProviders(runtimeId, headers).getOrThrow().providers
            .filter { it.enabled }.map { it.id to it.name }.also { requireCurrent() }
    }

    suspend fun freshCandidates(provider: ProviderId, path: String): List<SessionSummary> {
        val rows = sessionClient.listSessions(profile, provider, headers).getOrThrow()
        requireCurrent()
        // These are only candidates. A fresh native snapshot is required before bind.
        return rows.filter { it.key.profile == profile && it.key.provider == provider &&
            it.canonicalMeta.runtimeId == runtimeId && it.canonicalMeta.cwd == path && !it.canonicalMeta.archived &&
            it.phase == RunPhase.IDLE }
    }

    suspend fun snapshot(key: SessionKey, path: String): SessionSnapshot {
        requireCurrent(); check(key.profile == profile)
        val snap = sessionClient.snapshot(key, headers).getOrThrow()
        requireCurrent()
        check(snap.key == key && snap.canonicalMeta.cwd == path && snap.canonicalMeta.runtimeId == runtimeId && !snap.canonicalMeta.archived) {
            "Native session has no confirmed worktree owner"
        }
        return snap
    }

    suspend fun stream(key: SessionKey, path: String): SessionStream {
        val initial = snapshot(key, path)
        return sessionClient.openStream(key, initial, headers).also {
            if (!isCurrent()) { it.close(); requireCurrent() }
        }
    }

    suspend fun requireFresh(key: SessionKey, path: String): SessionSnapshot =
        snapshot(key, path).also {
            check(it.runState.phase == RunPhase.IDLE && it.runState.activeTurnId == null && it.messages.none { row -> row.role == "user" } &&
                it.canonicalMeta.queuedCount == 0 && it.pendingApprovals.isEmpty()) { "Select an unused, idle native session" }
        }

    /** Native provider create, not a Kotlin draft. Bind only after canonical owner evidence. */
    suspend fun create(provider: ProviderId, path: String, model: String?, acpProvider: String?): SessionSnapshot {
        requireCurrent()
        check(provider != ProviderId.PASEO)
        if (provider == ProviderId.ACP) check(!acpProvider.isNullOrBlank()) { "Select an ACP provider" }
        val created = sessionClient.createSession(profile, provider, buildJsonObject {
            put("cwd", path)
            model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
            acpProvider?.takeIf { provider == ProviderId.ACP }?.let { put("providerId", it) }
        }, runtimeId = runtimeId).getOrThrow()
        requireCurrent()
        check(created.key.profile == profile && created.key.provider == provider && created.key.conversationId.isNotBlank()) { "Native creation receipt unavailable" }
        return requireFresh(created.key, path)
    }
}
