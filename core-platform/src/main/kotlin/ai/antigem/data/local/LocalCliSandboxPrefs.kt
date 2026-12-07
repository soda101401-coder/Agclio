package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Unified local Android CLI nested-sandbox preference (default: OFF).
 *
 * Android already provides app-level UID/SELinux isolation, while Linux nested
 * sandboxes (bubblewrap / user namespaces) commonly fail under PRoot/Termux.
 * Turning this on allows Codex, Claude, AGY, and Paseo to use their native
 * nested sandboxes on local runtimes.
 */
object LocalCliSandboxPrefs {
    private const val PREFS_NAME = "local_cli_sandbox_prefs"
    private const val KEY_ENABLED = "local_cli_sandbox_enabled"

    private val state = MutableStateFlow(false)
    @Volatile private var initialized = false

    private fun ensureLoaded(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            state.value = prefs.getBoolean(KEY_ENABLED, false)
            initialized = true
        }
    }

    fun isEnabled(context: Context): Boolean {
        ensureLoaded(context)
        return state.value
    }

    fun observeEnabled(context: Context): StateFlow<Boolean> {
        ensureLoaded(context)
        return state.asStateFlow()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        ensureLoaded(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        state.value = enabled
    }
}
