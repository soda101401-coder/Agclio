package com.agclio.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.EnumMap

enum class LocalCliSandboxAgent(val key: String) {
    CLAUDE("claude"),
    CODEX("codex"),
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
    private fun store(context: Context) = LocalCliSandboxFlagStore(
        java.io.File(context.applicationContext.filesDir.canonicalFile, ".agclio/cli-sandbox")
    )

    private fun read(context: Context, agent: LocalCliSandboxAgent): Boolean = runCatching {
        store(context).read(agent) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(keyFor(agent), false)
        }
    }.getOrElse { failure ->
        // A damaged setting does not authorize wider access. Keep native policy
        // instead of silently converting an unreadable explicit choice to OFF.
        android.util.Log.w("LocalCliSandboxPrefs", "Unable to read CLI sandbox intent", failure)
        true
    }

    fun isEnabled(context: Context, agent: LocalCliSandboxAgent): Boolean = read(context, agent)

    fun observeEnabled(context: Context, agent: LocalCliSandboxAgent): StateFlow<Boolean> {
        states.getValue(agent).value = read(context, agent)
        return states.getValue(agent).asStateFlow()
    }

    fun setEnabled(context: Context, agent: LocalCliSandboxAgent, enabled: Boolean) {
        runCatching { store(context).write(agent, enabled) }
            .onSuccess { states.getValue(agent).value = enabled }
            .onFailure { android.util.Log.w("LocalCliSandboxPrefs", "Unable to save CLI sandbox intent", it) }
    }
}
