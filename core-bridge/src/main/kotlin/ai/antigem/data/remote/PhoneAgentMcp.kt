package ai.antigem.data.remote

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A process-only credential for the existing phone route, never a native config or a system grant. */
object PhoneAgentMcp {
    internal const val HEADER = "X-Agclio-Local-Phone"
    private const val MAX_OPEN_GRANTS = 64

    data class Client(val runtimeId: String, val providerId: String, val name: String)

    private class Grant(val agent: AgentKind, val owner: Any, val client: Client, val alive: () -> Boolean) {
        var listedTools = false
    }

    @Volatile private var grants = emptyMap<String, Grant>()
    private val observedDiscovery = MutableStateFlow(emptySet<Client>())
    /** A successful nonempty tools/list for the named managed connection, not an approval or action. */
    val discovered = observedDiscovery.asStateFlow()

    private fun publishDiscovery() {
        observedDiscovery.value = grants.values.filter { it.listedTools }.map { it.client }.toSet()
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled && !local()) return
        AutomationControl.initialize(context)
        if (AutomationControl.status.value.shareWithLocalAgents == enabled) return
        grants = emptyMap()
        observedDiscovery.value = emptySet()
        AutomationControl.configure(context, shareWithLocalAgents = enabled)
    }

    private fun local(): Boolean = !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()

    fun canOffer(context: Context, agent: AgentKind): Boolean {
        AutomationControl.initialize(context)
        return local() && AutomationControl.status.value.shareWithLocalAgents &&
            AndroidAutomation.isServiceRunning() && agent in AgentPreferences.enabledSync(context)
    }

    @Synchronized
    fun offer(context: Context, agent: AgentKind, owner: Any, client: Client, alive: () -> Boolean): AndroidAutomationMcpPreset? {
        if (!canOffer(context, agent) || !alive()) return null
        val port = AndroidLocalBridgeServer.instance.listeningPort() ?: return null
        grants = grants.filterValues { it.alive() }
        publishDiscovery()
        grants.entries.firstOrNull { (_, grant) -> grant.agent == agent && grant.owner === owner }?.let {
            return AndroidAutomationMcpPreset.forManagedClient(port, it.key)
        }
        if (grants.size >= MAX_OPEN_GRANTS) return null
        val token = UUID.randomUUID().toString()
        grants = grants + (token to Grant(agent, owner, client, alive))
        return AndroidAutomationMcpPreset.forManagedClient(port, token)
    }

    internal fun accepts(context: Context, token: String): Boolean =
        grants[token]?.let { canOffer(context, it.agent) && it.alive() } == true

    @Synchronized
    internal fun toolsListed(context: Context, token: String) {
        if (!accepts(context, token)) return
        grants[token]?.listedTools = true
        publishDiscovery()
    }
}
