package com.agclio.data.adb

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Serialized, reusable Shizuku UserService connection.
 *
 * Binding starts a shell-uid process, so binding for every command dominated command latency.
 * Keep the binder alive across calls and release the process with [close]. A dead binder or
 * revoked authorization is detected on the next call and a dispatched command is never replayed.
 */
internal class ShizukuUserServiceSession(
    context: Context,
    service: Class<*>,
    tag: String,
    serviceVersion: Int = 2,
) {
    private val args = Shizuku.UserServiceArgs(ComponentName(context.applicationContext, service))
        .tag(tag)
        // v2 uses the com.agclio private Binder descriptors; recreate older service instances.
        .version(serviceVersion)
        .processNameSuffix(tag)
        .daemon(false)
    private val mutex = Mutex()
    private var binder: IBinder? = null
    private var connection: ServiceConnection? = null
    private var closed = false

    suspend fun <T> use(block: suspend (IBinder) -> T): T = mutex.withLock {
        check(!closed) { "Shizuku 服务已关闭" }
        val status = ShizukuAutomation.status()
        check(status == ShizukuAutomation.Status.READY) { status.label }
        if (binder?.isBinderAlive != true) {
            dropLocked()
            binder = bindLocked()
        }
        val service = checkNotNull(binder)
        try {
            withContext(Dispatchers.IO) {
                val current = ShizukuAutomation.status()
                check(current == ShizukuAutomation.Status.READY) { current.label }
                block(service)
            }
        } catch (error: Throwable) {
            if (!service.isBinderAlive) dropLocked()
            throw error
        }
    }

    suspend fun close() = mutex.withLock {
        closed = true
        dropLocked()
    }

    private suspend fun bindLocked(): IBinder {
        val bound = try {
            withContext(Dispatchers.Main.immediate) {
                withTimeoutOrNull(BIND_TIMEOUT_MS) {
                    suspendCancellableCoroutine<IBinder> { continuation ->
                        val listener = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                                if (connection !== this) return
                                if (service != null && service.isBinderAlive) {
                                    binder = service
                                    if (continuation.isActive) continuation.resume(service)
                                } else if (continuation.isActive) {
                                    continuation.resumeWithException(
                                        IllegalStateException("Shizuku 服务未返回可用 Binder")
                                    )
                                }
                            }

                            override fun onServiceDisconnected(name: ComponentName?) {
                                if (connection === this) binder = null
                            }

                            override fun onBindingDied(name: ComponentName?) {
                                if (connection === this) binder = null
                            }
                        }
                        connection = listener
                        try {
                            Shizuku.bindUserService(args, listener)
                        } catch (error: Throwable) {
                            if (connection === listener) connection = null
                            if (continuation.isActive) continuation.resumeWithException(error)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            dropLocked()
            throw error
        }
        if (bound != null) return bound
        dropLocked()
        error("Shizuku 服务连接超时，请确认服务仍在运行。")
    }

    private suspend fun dropLocked() {
        val conn = connection
        connection = null
        binder = null
        if (conn == null) return
        withContext(NonCancellable) {
            withContext(Dispatchers.Main.immediate) {
                runCatching { Shizuku.unbindUserService(args, conn, true) }
            }
        }
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 10_000L
    }
}
