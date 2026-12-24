package ai.antigem.data.agent

import android.content.Context
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which agents the app runs. Antigravity is on and Claude Code off until the user picks on first launch; at least
 * one always stays on.
 */
class AgentPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init { _enabled.value=read(prefs);_hasChosen.value=prefs.getBoolean(KEY_CHOSEN,false) }
    val enabled:StateFlow<Set<AgentKind>> = _enabled.asStateFlow()
    /** The first-launch agent choice was made. */
    val hasChosen: StateFlow<Boolean> = _hasChosen.asStateFlow()

    /** Saves the agent selection (ignored when empty). */
    fun setEnabled(agents: Set<AgentKind>) {
        if (agents.isEmpty()) return
        publish(prefs,agents)
    }

    companion object {
        private val _enabled=MutableStateFlow(setOf(AgentKind.AGY))
        private val _hasChosen=MutableStateFlow(false)
        private const val PREFS = "agent_prefs"
        private fun publish(prefs:android.content.SharedPreferences,agents:Set<AgentKind>){
            require(agents.isNotEmpty());check(prefs.edit().apply{AgentKind.entries.forEach{putBoolean(key(it),it in agents)};putBoolean(KEY_CHOSEN,true)}.commit()){ "Provider selection projection not saved" }
            _enabled.value=agents;_hasChosen.value=true
        }
        fun publishRustSelection(context:Context,agents:Set<AgentKind>)=publish(context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE),agents)
        private const val KEY_CHOSEN = "agents_chosen"

        private fun key(agent: AgentKind) = "enabled_" + agent.name.lowercase()

        private fun default(agent: AgentKind) = agent == AgentKind.AGY

        private fun read(prefs: android.content.SharedPreferences): Set<AgentKind> =
            AgentKind.entries.filter { prefs.getBoolean(key(it), default(it)) }.toSet().ifEmpty { setOf(AgentKind.AGY) }

        /** The first-launch agent choice was made, read synchronously (the server does not start before it). */
        fun hasChosenSync(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CHOSEN, false)

        /** Enabled agents, read synchronously (bridge launch). */
        fun enabledSync(context: Context): Set<AgentKind> =
            read(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
