package ai.antigem.data.agent.acp

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironmentIdentity
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AcpProviderConfigDto
import ai.antigem.data.session.AcpProviderSource
import ai.antigem.data.session.AcpRegistryResponse
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import ai.antigem.domain.model.AgentKind
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

@Serializable
data class AcpProvider(
    val id: String,
    val name: String,
    val command: List<String>,
    val directory: String = "",
    val environment: Map<String, String> = emptyMap(),
    val mcpServers: JsonArray = JsonArray(emptyList()),
    val enabled: Boolean = true,
    val registryId: String? = null,
    val usesAgyAccount: Boolean = false,
    val iconUrl: String? = null,
    val version: String? = null,
    val managedInstallDir: String? = null,
    val detectedRuntimeId: String? = null,
) {
    internal val usesManagedAgyAccount: Boolean get() = id == "agy" || usesAgyAccount
}

class AcpPreferences private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = context.getSharedPreferences("acp_providers", Context.MODE_PRIVATE)
    private val registryMutex = Mutex()
    private val registryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableProviders = MutableStateFlow(emptyList<AcpProvider>())
    val providers = mutableProviders.asStateFlow()

    data class RegistrySelection internal constructor(
        val scope: String,
        val baseUrl: String,
        val remote: Boolean,
        val runtimeId: String,
        val runtimeIdentity: RuntimeEnvironmentIdentity,
    )

    private data class RegistryProjection(val selection: RegistrySelection, val providers: List<AcpProvider>)
    @Volatile private var registryProjection: RegistryProjection? = null

    fun captureRegistrySelection(): RegistrySelection {
        val runtime = RuntimeEnvironments.current(app)
        return RegistrySelection(RustPublicServices.sharedBridgeScope(), AuthPreferences.currentBridgeHttpUrl,
            AuthPreferences.isRemoteEndpoint(), runtime.id, runtime.identity)
    }

    fun requireRegistrySelection(selection: RegistrySelection, localOnly: Boolean = false) {
        check(selection == captureRegistrySelection() && (!localOnly || !selection.remote)) {
            "ACP 注册表运行环境或连接已切换，请重试。"
        }
    }

    private fun AcpProvider.toDto() = AcpProviderConfigDto(
        id = id, name = name, command = command, directory = directory, environment = environment,
        mcpServers = mcpServers, enabled = enabled, registryId = registryId, usesAgyAccount = usesAgyAccount,
        iconUrl = iconUrl, version = version, managedInstallDir = managedInstallDir, detectedRuntimeId = detectedRuntimeId,
        source = if (managedInstallDir.isNullOrBlank()) AcpProviderSource.MANUAL else AcpProviderSource.MANAGED,
    )

    private fun AcpProviderConfigDto.toProvider() = AcpProvider(
        id = id, name = name, command = command, directory = directory, environment = environment,
        mcpServers = mcpServers, enabled = enabled, registryId = registryId, usesAgyAccount = usesAgyAccount,
        iconUrl = iconUrl, version = version, managedInstallDir = managedInstallDir, detectedRuntimeId = detectedRuntimeId,
    )

    private fun project(selection: RegistrySelection, response: AcpRegistryResponse) {
        requireRegistrySelection(selection)
        check(response.success) { "ACP 注册表未确认更新。" }
        val confirmed = response.providers.map { it.toProvider() }
        registryProjection = RegistryProjection(selection, confirmed)
        mutableProviders.value = confirmed
    }

    /** The Rust receipt is the only writable registry. A scope switch cannot publish another host's response. */
    private suspend fun <T> registry(
        selection: RegistrySelection,
        operation: suspend (AgclioV2ServicesClient, AcpRegistryResponse, () -> Unit) -> T,
    ): T = registryMutex.withLock {
        requireRegistrySelection(selection)
        var generation = if (selection.remote) null else LocalServerManager.rustHostConnection().generation
        fun validate() {
            requireRegistrySelection(selection)
            if (!selection.remote && generation != null) {
                check(LocalServerManager.rustHostConnection().generation == generation) { "ACP Rust 服务已重启，请重试。" }
            }
        }
        val client = AgclioV2ServicesClient(
            baseUrlProvider = { selection.baseUrl },
            requestAuthorizer = { request ->
                validate()
                val authorized = RustPublicServices.routeSharedBridge(request, selection.scope, AgclioSessionClient.CAPABILITY)
                if (!selection.remote) {
                    val host = LocalServerManager.rustHostConnection()
                    val endpoint = checkNotNull(host.baseUrl).toHttpUrl()
                    check(authorized.url.scheme == endpoint.scheme && authorized.url.host == endpoint.host && authorized.url.port == endpoint.port) {
                        "ACP Rust 服务已切换。"
                    }
                    if (generation == null) generation = checkNotNull(host.generation)
                    check(host.generation == generation) { "ACP Rust 服务已重启，请重试。" }
                }
                validate()
                authorized
            },
        )
        val legacy = !selection.remote && (prefs.contains("providers") || prefs.contains("custom"))
        val current = if (legacy) {
            // Do not silently erase a malformed legacy registry. The native import is atomic/idempotent.
            val saved = prefs.getString("providers", null)
            val old = if (saved != null) Json.decodeFromString<List<AcpProvider>>(saved)
                else listOfNotNull(prefs.getString("custom", null)?.let { Json.decodeFromString<AcpProvider>(it).copy(id = "custom") })
            client.importLegacyAcpProviders(old.map { it.toDto() }).getOrThrow().also {
                validate()
                check(it.success && it.legacyAndroidImported) { "ACP 注册表迁移未确认。" }
                prefs.edit().remove("providers").remove("custom").commit()
            }
        } else client.getAcpRegistry().getOrThrow()
        validate()
        project(selection, current)
        operation(client, current, ::validate)
    }

    suspend fun ensureLegacyRegistryImported() {
        if (!AuthPreferences.isRemoteEndpoint() && (prefs.contains("providers") || prefs.contains("custom"))) refreshRegistry()
    }

    suspend fun refreshRegistry(discover: Boolean = false, selection: RegistrySelection = captureRegistrySelection()): List<AcpProvider> {
        return registry(selection) { client, current, validate ->
            if (!discover) current.providers.map { it.toProvider() }
            else {
                val discovered = client.discoverAcpProviders(runtimeId = selection.runtimeId.takeUnless { selection.remote }).getOrThrow()
                validate()
                discovered.providers.map { it.toProvider() }
            }
        }
    }

    suspend fun save(provider: AcpProvider, selection: RegistrySelection = captureRegistrySelection()) {
        require(provider.id == "custom" || provider.id.startsWith("provider:"))
        registry(selection) { client, _, validate ->
            val response = client.upsertAcpProvider(provider.toDto()).getOrThrow()
            validate()
            project(selection, response)
        }
    }

    suspend fun remove(id: String, selection: RegistrySelection = captureRegistrySelection()) {
        registry(selection) { client, current, validate ->
            // Already absent is an authoritative native read (including a lost delete receipt).
            val response = if (current.providers.none { it.id == id }) current else client.deleteAcpProvider(id).getOrThrow()
            validate()
            project(selection, response)
        }
    }

    init {
        val auth = AuthPreferences.getInstance(app)
        registryScope.launch {
            combine(auth.observeBridgeEndpoints(), auth.observeRemoteMode(), auth.observeRemoteRequestHeaders(),
                LocalServerManager.rustHostStatus, RuntimeEnvironments.observeCurrent(app)) { _, _, _, _, _ -> Unit }
                .collectLatest {
                    val selected = captureRegistrySelection()
                    if (registryProjection?.selection != selected) mutableProviders.value = emptyList()
                    if (RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) {
                        try { refreshRegistry() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { /* Keep only the confirmed projection; explicit retry reports the error. */ }
                    }
                }
        }
    }

    private val mutableAgyFullAccess = MutableStateFlow(prefs.getBoolean("agy_full_access", false))
    val agyFullAccessState = mutableAgyFullAccess.asStateFlow()
    var agyFullAccess: Boolean
        get() = mutableAgyFullAccess.value
        set(value) {
            prefs.edit().putBoolean("agy_full_access", value).apply()
            mutableAgyFullAccess.value = value
        }

    private val mutableMemoryMcpAutoInject = MutableStateFlow(prefs.getBoolean("memory_mcp_auto_inject", false))
    val memoryMcpAutoInjectState = mutableMemoryMcpAutoInject.asStateFlow()
    var memoryMcpAutoInject: Boolean
        get() = mutableMemoryMcpAutoInject.value
        set(value) {
            prefs.edit().putBoolean("memory_mcp_auto_inject", value).apply()
            mutableMemoryMcpAutoInject.value = value
        }

    fun selection(agent: AgentKind): String {
        // Keep an explicitly chosen protocol, including the old native Hub.
        prefs.getString(agent.name, null)?.let { saved ->
            // Preserve Hub; previously selected custom AGY providers no longer
            // determine the launch of a new AGY conversation.
            return when {
                agent == AgentKind.AGY && saved !in setOf("", "acp") -> "acp"
                registered(saved)?.usesManagedAgyAccount == true -> ""
                else -> saved
            }
        }
        // Prefer Google's official ACP in the supported independent Linux
        // runtime, regardless of whether the APK retains a legacy Hub asset.
        // Explicit protocol preferences and existing conversation ownership
        // remain unchanged.
        if (agent == AgentKind.AGY &&
            ai.antigem.data.local.LocalServerManager.rustHostAvailable(app) &&
            ai.antigem.data.local.RuntimeEnvironments.independentDistro(
                ai.antigem.data.local.RuntimeEnvironments.current(app))?.libc ==
                ai.antigem.data.local.RuntimeLibc.GLIBC) return "acp"
        return ""
    }

    @Synchronized
    fun selectIfUnset(agent: AgentKind, provider: String) {
        if (!prefs.contains(agent.name)) select(agent, provider)
    }

    @Synchronized
    fun select(agent: AgentKind, provider: String) {
        require(agent != AgentKind.AGY || provider in setOf("", "acp")) { "AGY supports official ACP or Hub only" }
        require(registered(provider)?.usesManagedAgyAccount != true) { "Use the built-in AGY ACP provider" }
        prefs.edit().putString(agent.name, provider).apply()
    }

    fun registered(id: String): AcpProvider? = registryProjection?.takeIf { it.selection == captureRegistrySelection() }?.providers?.firstOrNull { it.id == id && it.enabled }
        ?.takeIf { it.detectedRuntimeId == null || it.detectedRuntimeId == RuntimeEnvironments.current(app).id }

    fun provider(agent: AgentKind): AcpProvider? = when (val selection = selection(agent)) {
        "acp" -> builtIn(agent)
        else -> registered(selection)
    }

    companion object {
        @Volatile private var instance: AcpPreferences? = null

        fun get(context: Context): AcpPreferences = instance ?: synchronized(this) {
            instance ?: AcpPreferences(context.applicationContext).also { instance = it }
        }

        internal fun decodeProviders(saved: String?, legacy: String?): List<AcpProvider> =
            saved?.let { runCatching { Json.decodeFromString<List<AcpProvider>>(it) }.getOrNull() }
                ?: listOfNotNull(legacy?.let {
                    runCatching { Json.decodeFromString<AcpProvider>(it).copy(id = "custom") }.getOrNull()
                })

        fun newId(): String = "provider:${java.util.UUID.randomUUID()}"

        fun builtIn(agent: AgentKind): AcpProvider? = when (agent) {
            AgentKind.AGY -> AcpProvider("agy", "Antigravity", listOf("agy", "acp"), registryId = "agy")
            AgentKind.CLAUDE -> AcpProvider("claude", "Claude Code", listOf("claude-agent-acp"), registryId = "claude-acp")
            AgentKind.OPENCODE -> AcpProvider("opencode", "OpenCode", listOf("opencode", "acp"), registryId = "opencode")
            AgentKind.CODEX -> AcpProvider("codex", "Codex", listOf("codex-acp"), registryId = "codex-acp")
            AgentKind.DSH -> AcpProvider("dsh", "DeepSeek Harness", listOf("dsh", "acp"), registryId = "deepseek-harness")
        }
    }
}

internal fun detectedAcpProviders(runtimeId: String, found: List<AcpProvider>): List<AcpProvider> {
    val builtInRegistryIds = AgentKind.entries.mapNotNull { AcpPreferences.builtIn(it)?.registryId }.toSet()
    return found.asSequence()
        .filter { it.id.isBlank() && !it.usesAgyAccount && it.registryId !in builtInRegistryIds && it.command.isNotEmpty() }
        .distinctBy { it.registryId ?: it.command.joinToString("\u0000") }
        .map { provider ->
            val key = provider.registryId ?: provider.command.joinToString("\u0000")
            val id = UUID.nameUUIDFromBytes("$runtimeId\u0000$key".toByteArray())
            provider.copy(id = "provider:local:$id", detectedRuntimeId = runtimeId)
        }.toList()
}

internal fun mergeAcpProviders(configured: List<AcpProvider>, detected: List<AcpProvider>): List<AcpProvider> =
    configured + detected.filterNot { local ->
        configured.any { saved ->
            (saved.detectedRuntimeId == null || saved.detectedRuntimeId == local.detectedRuntimeId) &&
                (saved.id == local.id || saved.command == local.command ||
                    local.registryId != null && saved.registryId == local.registryId)
        }
    }
