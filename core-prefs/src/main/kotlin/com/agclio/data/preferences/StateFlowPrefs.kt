package com.agclio.data.preferences

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared boilerplate helper for SharedPreferences-backed singleton StateFlows.
 * Preserves existing preference file names and key schemas while unifying lazy
 * initialization, thread-safe caching, and atomic state+disk updates.
 */
class StateFlowPrefs<T>(
    private val prefsName: String,
    defaultValue: T,
    private val read: (SharedPreferences) -> T,
    private val write: SharedPreferences.Editor.(T) -> Unit,
) {
    @Volatile
    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(defaultValue)
    val state: StateFlow<T> = _state.asStateFlow()

    @Synchronized
    fun ensureInit(context: Context): SharedPreferences {
        prefs?.let { return it }
        val sp = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs = sp
        _state.value = read(sp)
        return sp
    }

    @Synchronized
    fun set(context: Context? = null, value: T) {
        if (context != null) ensureInit(context)
        if (_state.value == value && prefs != null) return
        _state.value = value
        prefs?.edit()?.apply { write(value) }?.apply()
    }

    @Synchronized
    fun update(context: Context? = null, transform: (T) -> T): T {
        if (context != null) ensureInit(context)
        val next = transform(_state.value)
        _state.value = next
        prefs?.edit()?.apply { write(next) }?.apply()
        return next
    }
}

inline fun <reified E : Enum<E>> SharedPreferences.getEnum(key: String, default: E): E {
    val stored = getString(key, null) ?: return default
    return enumValues<E>().firstOrNull { it.name == stored } ?: default
}
