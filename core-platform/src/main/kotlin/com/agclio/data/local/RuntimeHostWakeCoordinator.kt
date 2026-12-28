package com.agclio.data.local

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock

internal interface RuntimeHostWakeLocks {
    val isCpuHeld: Boolean
    val isWifiHeld: Boolean
    fun acquireCpu(timeoutMs: Long)
    fun releaseCpu()
    fun acquireWifi()
    fun releaseWifi()
}

internal class AndroidRuntimeHostWakeLocks(
    private val context: Context,
) : RuntimeHostWakeLocks {
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override val isCpuHeld: Boolean
        get() = cpuLock?.isHeld == true

    override val isWifiHeld: Boolean
        get() = wifiLock?.isHeld == true

    override fun acquireCpu(timeoutMs: Long) {
        val lock = cpuLock ?: checkNotNull(context.getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Agclio:runtime")
            .apply { setReferenceCounted(false) }
            .also { cpuLock = it }
        lock.acquire(timeoutMs)
    }

    override fun releaseCpu() {
        val lock = cpuLock
        if (lock != null && lock.isHeld) {
            lock.release()
        }
    }

    override fun acquireWifi() {
        if (wifiLock?.isHeld == true) return
        val lock = wifiLock ?: (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Agclio:runtime:wifi")
            ?.apply { setReferenceCounted(false) }
            ?.also { wifiLock = it }
            ?: return
        if (!lock.isHeld) {
            lock.acquire()
        }
    }

    override fun releaseWifi() {
        val lock = wifiLock
        if (lock != null && lock.isHeld) {
            lock.release()
        }
    }
}

/**
 * Coordinates the `:runtime` process CPU partial wake lock and low-latency Wi-Fi lock
 * across main-thread lifecycle transitions and I/O-thread PTY activity refreshes.
 */
internal class RuntimeHostWakeCoordinator(
    private val locks: RuntimeHostWakeLocks,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val monitor = Any()
    private var lastWakeRefreshMs = 0L
    private var hasRefreshed = false
    private var destroyed = false

    val isCpuHeld: Boolean
        get() = synchronized(monitor) { locks.isCpuHeld }

    fun noteActiveIo(foreground: Boolean) {
        synchronized(monitor) {
            if (!foreground || destroyed) return
            val now = clockMs()
            if (hasRefreshed && now - lastWakeRefreshMs < WAKE_REFRESH_THROTTLE_MS) return
            lastWakeRefreshMs = now
            hasRefreshed = true
            runCatching { locks.acquireCpu(ACTIVE_PTY_WAKE_TIMEOUT_MS) }
            runCatching { locks.acquireWifi() }
        }
    }

    fun sync(needed: Boolean, hasNonInteractiveJob: Boolean) {
        synchronized(monitor) {
            if (destroyed) return
            if (needed) {
                val timeoutMs = if (hasNonInteractiveJob) ACTIVE_BUILD_WAKE_TIMEOUT_MS else ACTIVE_PTY_WAKE_TIMEOUT_MS
                val now = clockMs()
                val shouldRefreshCpu = !locks.isCpuHeld ||
                    (hasNonInteractiveJob && (!hasRefreshed || now - lastWakeRefreshMs >= WAKE_REFRESH_THROTTLE_MS))
                if (shouldRefreshCpu) {
                    lastWakeRefreshMs = now
                    hasRefreshed = true
                    runCatching { locks.acquireCpu(timeoutMs) }
                }
                runCatching { locks.acquireWifi() }
            } else {
                runCatching { locks.releaseCpu() }
                runCatching { locks.releaseWifi() }
            }
        }
    }

    fun releaseAll() {
        synchronized(monitor) {
            destroyed = true
            runCatching { locks.releaseCpu() }
            runCatching { locks.releaseWifi() }
        }
    }

    companion object {
        internal const val ACTIVE_PTY_WAKE_TIMEOUT_MS = 2L * 60L * 1000L
        internal const val ACTIVE_BUILD_WAKE_TIMEOUT_MS = 10L * 60L * 1000L
        internal const val WAKE_REFRESH_THROTTLE_MS = 30L * 1000L
    }
}
