package ai.antigem.data.automation

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Settings grants and real connected service callbacks are intentionally independent. */
internal fun observeAccessibilityGrant(
    read: () -> Boolean,
    subscribe: (() -> Unit) -> AutoCloseable,
): Flow<Boolean> = callbackFlow {
    val registration = subscribe { trySend(read()) }
    // Register first, then read: no setting change between the snapshot and observer subscription.
    try {
        trySend(read())
        awaitClose()
    } finally {
        registration.close()
    }
}.distinctUntilChanged()

internal fun observeAccessibilityGrant(context: Context, read: () -> Boolean): Flow<Boolean> =
    observeAccessibilityGrant(read) { changed ->
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = changed()
        }
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            false,
            observer,
        )
        AutoCloseable { resolver.unregisterContentObserver(observer) }
    }

/** An enabled Settings checkbox is not a successful service bind. */
internal suspend fun awaitAccessibilityConnection(
    running: StateFlow<Boolean>,
    isGranted: () -> Boolean,
    timeoutMs: Long = 5_000L,
): Result<Unit> {
    if (!running.value) withTimeoutOrNull(timeoutMs) { running.first { it } }
    if (running.value) return Result.success(Unit)
    return Result.failure(IllegalStateException(
        if (isGranted()) "Android 已授权无障碍服务，但服务尚未运行。请在系统无障碍设置中重新开启并确认连接。"
        else "Android 未接受无障碍授权，请在系统设置中确认。"
    ))
}
