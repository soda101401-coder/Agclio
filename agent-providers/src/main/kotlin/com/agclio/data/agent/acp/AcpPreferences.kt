package com.agclio.data.agent.acp

import android.content.Context
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeEnvironmentIdentity
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AcpProviderConfigDto
import com.agclio.data.session.AcpProviderSource
import com.agclio.data.session.AcpRegistryResponse
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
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
import com.agclio.domain.model.AgentKind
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
        val current = client.getAcpRegistry().getOrThrow()
        validate()
        project(selection, current)
        operation(client, current, ::validate)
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

    /** Compare the selected registration against the latest native row, then
     * delete that exact row in the existing Rust registry transaction. */
    suspend fun removeManaged(provider: AcpProvider, selection: RegistrySelection): Boolean =
        registry(selection) { client, current, validate ->
            val row = current.providers.firstOrNull { it.id == provider.id } ?: return@registry false
            check(row.toProvider() == provider) { "ACP 安装状态已变更，请刷新后重试。" }
            val response = client.deleteAcpProviderIfUnchanged(row).getOrThrow()
            validate()
            project(selection, response)
            true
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

    fun selection(agent: AgentKind): String = savedAcpTransport(
        agent, prefs.getString(agent.name, null),
        local = !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode,
    ) {
        registered(it)?.usesManagedAgyAccount == true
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

/** New local AGY sessions default to official ACP. Persisted explicit choices and
 * the native remote/Cloud route are independent of this local default. */
internal fun savedAcpTransport(
    agent: AgentKind, saved: String?, local: Boolean, isManagedAgyAccount: (String) -> Boolean,
): String {
    if (saved == null) return if (local && agent == AgentKind.AGY) "acp" else ""
    return when {
        // Preserve the previous explicit AGY transport migration.
        agent == AgentKind.AGY && saved !in setOf("", "acp") -> "acp"
        isManagedAgyAccount(saved) -> ""
        else -> saved
    }
}
