package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Gates low-level developer diagnostics, kernel/socket/probe inspectors,
 * and raw runtime inventory behind an explicit opt-in switch (default off).
 */
object DeveloperDebugPrefs {
    private const val PREFS_NAME = "developer_debug_prefs"
    private const val KEY_ENABLED = "developer_debug_enabled"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Synchronized
    fun ensureInit(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _enabled.value = sp.getBoolean(KEY_ENABLED, false)
    }

    fun isEnabled(context: Context): Boolean {
        ensureInit(context)
        return _enabled.value
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        ensureInit(context)
        _enabled.value = enabled
        prefs?.edit()?.putBoolean(KEY_ENABLED, enabled)?.apply()
    }
}
