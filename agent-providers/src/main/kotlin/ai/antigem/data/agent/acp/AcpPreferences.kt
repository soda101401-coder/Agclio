package ai.antigem.data.agent.acp

import android.content.Context
import ai.antigem.domain.model.AgentKind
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
) {
    internal val usesManagedAgyAccount: Boolean get() = id == "agy" || usesAgyAccount
}

class AcpPreferences private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = context.getSharedPreferences("acp_providers", Context.MODE_PRIVATE)
    private val mutableProviders = MutableStateFlow(
        decodeProviders(prefs.getString("providers", null), prefs.getString("custom", null))
    )
    val providers = mutableProviders.asStateFlow()

    @Synchronized
    fun save(provider: AcpProvider) {
        require(provider.id == "custom" || provider.id.startsWith("provider:"))
        val current = providers.value
        store(if (current.any { it.id == provider.id }) current.map {
            if (it.id == provider.id) provider else it
        } else current + provider)
    }

    @Synchronized
    fun remove(id: String) = store(providers.value.filterNot { it.id == id })

    private fun store(providers: List<AcpProvider>) {
        prefs.edit().putString("providers", Json.encodeToString(providers)).remove("custom").apply()
        mutableProviders.value = providers
    }

    var agyFullAccess: Boolean
        get() = prefs.getBoolean("agy_full_access", false)
        set(value) { prefs.edit().putBoolean("agy_full_access", value).apply() }

    fun agyDisabledTools(runtimeId: String): Set<String> =
        prefs.getStringSet("agy_disabled_tools:" + runtimeId, emptySet()).orEmpty().toSet()

    /** Legacy filters are retained for review, never sent to the official ACP server. */
    fun agyLegacyToolFilterAcknowledged(runtimeId: String): Boolean =
        prefs.getBoolean("agy_legacy_tool_filter_ack:" + runtimeId, false)

    fun acknowledgeAgyLegacyToolFilter(runtimeId: String) {
        check(prefs.edit().putBoolean("agy_legacy_tool_filter_ack:" + runtimeId, true).commit())
    }

    internal fun requiresAgyToolFilterMigration(runtimeId: String, saved: List<String>?): Boolean =
        !agyLegacyToolFilterAcknowledged(runtimeId) &&
            (agyDisabledTools(runtimeId).isNotEmpty() || !saved.isNullOrEmpty())

    // Kept temporarily for source compatibility until the old page is removed.
    fun setAgyDisabledTools(runtimeId: String, tools: Set<String>) {
        require(tools.size <= 512 && tools.all { ai.antigem.data.agent.agy.AgyNativeToolsManager.validName(it) })
        prefs.edit().putStringSet("agy_disabled_tools:" + runtimeId, tools.toSet()).apply()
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
            AgentKind.AGY -> AcpProvider("agy", "Antigravity", listOf("agy", "acp"))
            AgentKind.OPENCODE -> AcpProvider("opencode", "OpenCode", listOf("opencode", "acp"))
            AgentKind.CODEX -> AcpProvider("codex", "Codex", listOf("codex-acp"))
            else -> null
        }
    }
}
