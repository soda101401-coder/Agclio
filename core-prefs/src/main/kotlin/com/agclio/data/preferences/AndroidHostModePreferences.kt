package com.agclio.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/** Android host lifetime, independent of the CLI residency/performance strategy. */
enum class AndroidHostMode {
    CONTINUOUS, ON_DEMAND;

    /** Unknown native activity is never evidence of idleness. */
    fun canSleep(activityVisible: Boolean, confirmedIdle: Boolean, retained: Boolean): Boolean =
        this == ON_DEMAND && !activityVisible && confirmedIdle && !retained
}

internal fun decodeAndroidHostMode(value: String?): AndroidHostMode =
    AndroidHostMode.entries.firstOrNull { it.name == value } ?: AndroidHostMode.CONTINUOUS

object AndroidHostModePreferences {
    private const val PREFS = "android_host_mode"
    private const val MODE = "mode"

    private val store = StateFlowPrefs(
        prefsName = PREFS,
        defaultValue = AndroidHostMode.CONTINUOUS,
        read = { sp -> decodeAndroidHostMode(sp.getString(MODE, null)) },
        write = { value -> putString(MODE, value.name) },
    )

    fun mode(context: Context): StateFlow<AndroidHostMode> {
        store.ensureInit(context)
        return store.state
    }

    fun setMode(context: Context, value: AndroidHostMode) {
        store.set(context, value)
    }
}
