package ai.antigem.data.local

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Lightweight process-wide bridge forwarding Android ComponentCallbacks2 memory-trim
 * signals to the active chat lifecycle manager so idle, non-focused local Agent daemons
 * can be gracefully retired before Android LMK terminates the app.
 */
object LocalAgentLifecycleSignal {
    private val _trimMemoryEvents = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val trimMemoryEvents: SharedFlow<Int> = _trimMemoryEvents.asSharedFlow()

    @Volatile
    var onReleaseForRuntimeSwitch: (suspend () -> Unit)? = null

    @Volatile
    var onRestoreAfterRuntimeSwitch: (() -> Unit)? = null

    fun notifyTrimMemory(level: Int) {
        _trimMemoryEvents.tryEmit(level)
    }

    suspend fun releaseForRuntimeSwitch() {
        onReleaseForRuntimeSwitch?.invoke()
    }

    fun restoreAfterRuntimeSwitch() {
        onRestoreAfterRuntimeSwitch?.invoke()
    }
}
