package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    private val selected = MutableStateFlow(AndroidHostMode.CONTINUOUS)
    private val selection = selected.asStateFlow()
    private var initialized = false

    @Synchronized
    fun mode(context: Context): StateFlow<AndroidHostMode> {
        if (!initialized) {
            selected.value = decodeAndroidHostMode(context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(MODE, null))
            initialized = true
        }
        return selection
    }

    @Synchronized
    fun setMode(context: Context, value: AndroidHostMode) {
        mode(context)
        if (selected.value == value) return
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(MODE, value.name).apply()
        selected.value = value
    }
}
