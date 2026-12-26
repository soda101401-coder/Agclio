package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.EnumMap

enum class LocalCliSandboxAgent(val key: String) {
    AGY("agy"),
    CLAUDE("claude"),
    CODEX("codex"),
    PASEO("paseo"),
}

/**
 * Per-agent local Android CLI nested-sandbox preference (default: OFF for every agent).
 *
 * Android already provides app-level UID/SELinux isolation, while Linux nested
 * sandboxes (bubblewrap / user namespaces) commonly fail under Android non-root Linux runtimes.
 * Turning an agent's switch on allows that agent to use its native nested sandbox
 * on local runtimes without affecting other agents.
 */
object LocalCliSandboxPrefs {
    private const val PREFS_NAME = "local_cli_sandbox_prefs"
    private fun keyFor(agent: LocalCliSandboxAgent): String = "local_cli_sandbox_enabled_${agent.key}"

    private val states = EnumMap<LocalCliSandboxAgent, MutableStateFlow<Boolean>>(LocalCliSandboxAgent::class.java).apply {
        LocalCliSandboxAgent.entries.forEach { put(it, MutableStateFlow(false)) }
    }
    @Volatile private var initialized = false

    private fun ensureLoaded(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            LocalCliSandboxAgent.entries.forEach { agent ->
                states.getValue(agent).value = prefs.getBoolean(keyFor(agent), false)
            }
            initialized = true
        }
    }

    fun isEnabled(context: Context, agent: LocalCliSandboxAgent): Boolean {
        ensureLoaded(context)
        return states.getValue(agent).value
    }

    fun observeEnabled(context: Context, agent: LocalCliSandboxAgent): StateFlow<Boolean> {
        ensureLoaded(context)
        return states.getValue(agent).asStateFlow()
    }

    fun setEnabled(context: Context, agent: LocalCliSandboxAgent, enabled: Boolean) {
        ensureLoaded(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(keyFor(agent), enabled).apply()
        states.getValue(agent).value = enabled
    }
}
