package ai.antigem.data.agent.acp

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironments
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
    private var configuredProviders = decodeProviders(prefs.getString("providers", null), prefs.getString("custom", null))
    private var localProviders = emptyList<AcpProvider>()
    private val mutableProviders = MutableStateFlow(configuredProviders)
    val providers = mutableProviders.asStateFlow()

    @Synchronized
    fun save(provider: AcpProvider) {
        require(provider.id == "custom" || provider.id.startsWith("provider:"))
        val current = configuredProviders
        store(if (current.any { it.id == provider.id }) current.map {
            if (it.id == provider.id) provider else it
        } else current + provider)
    }

    @Synchronized
    fun remove(id: String) {
        localProviders = localProviders.filterNot { it.id == id }
        store(configuredProviders.filterNot { it.id == id })
    }

    @Synchronized
    internal fun publishLocalDiscovery(runtimeId: String, found: List<AcpProvider>) {
        localProviders = detectedAcpProviders(runtimeId, found)
        publishProviders()
    }

    private fun publishProviders() {
        mutableProviders.value = mergeAcpProviders(configuredProviders, localProviders)
    }

    private fun store(providers: List<AcpProvider>) {
        prefs.edit().putString("providers", Json.encodeToString(providers)).remove("custom").apply()
        configuredProviders = providers
        publishProviders()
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

    fun registered(id: String): AcpProvider? = providers.value.firstOrNull { it.id == id && it.enabled }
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
