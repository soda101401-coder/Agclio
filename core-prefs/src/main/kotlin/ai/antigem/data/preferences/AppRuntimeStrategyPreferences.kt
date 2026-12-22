package ai.antigem.data.preferences

import ai.antigem.domain.AppRuntimeStrategy
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-wide preference; keys supplied by runtime are stable opaque instance-scope keys. */
object AppRuntimeStrategyPreferences {
    private const val PREFS = "app_runtime_strategy"
    private const val STRATEGY = "strategy"
    private const val RECENT = "recent"
    private const val STOPPED = "explicitly_stopped"
    private val selected = MutableStateFlow(AppRuntimeStrategy.BALANCED)
    private val selection = selected.asStateFlow()
    private var prefs: SharedPreferences? = null
    private var cachedRecent: List<String>? = null
    private var cachedStopped: Set<String>? = null

    private fun initialized(context: Context): SharedPreferences =
        prefs ?: context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also {
            selected.value = decodeAppRuntimeStrategy(it.getString(STRATEGY, null))
            prefs = it
        }

    @Synchronized
    fun strategy(context: Context): StateFlow<AppRuntimeStrategy> {
        initialized(context)
        return selection
    }

    @Synchronized
    fun setStrategy(context: Context, value: AppRuntimeStrategy) {
        val store = initialized(context)
        if (selected.value == value) return
        store.edit().putString(STRATEGY, value.name).apply()
        selected.value = value
    }

    @Synchronized
    fun recent(context: Context): List<String> {
        cachedRecent?.let { return it }
        return initialized(context).getString(RECENT, null).orEmpty().lineSequence()
            .filter { it.isNotBlank() }.distinct().take(MAX_RECENT_RUNTIMES).toList()
            .also { cachedRecent = it }
    }

    @Synchronized
    fun recordUse(context: Context, key: String) {
        if (key.isBlank() || '\n' in key || '\r' in key) return
        val previous = recent(context)
        if (previous.firstOrNull() == key) return
        val next = updateRecentRuntimeKeys(previous, key)
        if (previous != next) {
            cachedRecent = next
            initialized(context).edit().putString(RECENT, next.joinToString("\n")).apply()
        }
    }

    @Synchronized
    fun explicitlyStopped(context: Context): Set<String> {
        cachedStopped?.let { return it }
        return initialized(context).getStringSet(STOPPED, emptySet()).orEmpty().toSet()
            .also { cachedStopped = it }
    }

    @Synchronized
    fun setStopped(context: Context, key: String, stopped: Boolean) {
        if (key.isBlank()) return
        val previous = explicitlyStopped(context)
        val next = if (stopped) previous + key else previous - key
        if (previous != next) {
            cachedStopped = next
            initialized(context).edit().putStringSet(STOPPED, next).apply()
        }
    }
}

internal const val MAX_RECENT_RUNTIMES = 32

internal fun decodeAppRuntimeStrategy(value: String?): AppRuntimeStrategy =
    AppRuntimeStrategy.entries.firstOrNull { it.name == value } ?: AppRuntimeStrategy.BALANCED

internal fun updateRecentRuntimeKeys(previous: List<String>, key: String): List<String> =
    (sequenceOf(key) + previous.asSequence()).distinct().take(MAX_RECENT_RUNTIMES).toList()
