package ai.antigem.data.adb

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.resume

/**
 * Coordinates the Shizuku-backed XMSF network workaround (research by Stardawn / HyperBridge)
 * so HyperOS CN ROMs accept native miui.focus.* Super Island payloads when Shizuku is active.
 */
object ShizukuHyperIslandBypass {
    private const val TAG = "ShizukuHyperIsland"
    private const val XMSF_PACKAGE = "com.xiaomi.xmsf"
    private const val OEM_DENY_CHAIN = 9
    private const val PRE_NOTIFY_DELAY_MS = 50L
    private const val RESTORE_DELAY_MS = 1000L
    private const val BIND_TIMEOUT_MS = 3500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dispatchMutex = Mutex()
    private val serviceBindMutex = Mutex()

    @Volatile
    private var cachedBinder: IBinder? = null
    @Volatile
    private var cachedConnection: ServiceConnection? = null
    @Volatile
    private var cachedArgs: Shizuku.UserServiceArgs? = null
    private var restoreJob: Job? = null

    fun isReady(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            Shizuku.getVersion() >= 13 &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun dispatchWithXmsfBlocked(
        context: Context,
        onBlockedFailed: (() -> Unit)? = null,
        action: () -> Unit,
    ) {
        val appContext = context.applicationContext
        scope.launch {
            dispatchMutex.withLock {
                if (!isReady()) {
                    runCatching(onBlockedFailed ?: action).onFailure {
                        Log.w(TAG, "Direct notification dispatch failed", it)
                    }
                    return@withLock
                }
                restoreJob?.cancel()
                restoreJob = null
                val blocked = setXmsfNetworkingEnabled(appContext, enabled = false)
                if (blocked) {
                    delay(PRE_NOTIFY_DELAY_MS)
                    runCatching(action).onFailure {
                        Log.w(TAG, "Bypassed notification dispatch failed", it)
                    }
                    restoreJob = scope.launch {
                        delay(RESTORE_DELAY_MS)
                        dispatchMutex.withLock {
                            if (!isActive) return@withLock
                            setXmsfNetworkingEnabled(appContext, enabled = true)
                        }
                    }
                } else {
                    Log.w(TAG, "XMSF firewall block failed; falling back to native notification")
                    runCatching(onBlockedFailed ?: action).onFailure {
                        Log.w(TAG, "Fallback notification dispatch failed", it)
                    }
                }
            }
        }
    }

    private suspend fun setXmsfNetworkingEnabled(context: Context, enabled: Boolean): Boolean {
        val uid = runCatching {
            context.packageManager.getPackageUid(XMSF_PACKAGE, 0)
        }.getOrNull() ?: return false

        if (!isReady()) return false

        // Primary path: Shizuku UserService (runs in shell/root UID where hidden APIs are open).
        if (invokeViaUserService(context, uid, enabled)) return true

        // Fallback path: direct ShizukuBinderWrapper on connectivity / network_management.
        return runCatching {
            invokeViaHookedBinder(uid, enabled)
            true
        }.onFailure {
            Log.w(TAG, "Hooked binder XMSF toggle failed (enabled=$enabled): ${it.message}")
        }.getOrDefault(false)
    }

    private suspend fun invokeViaUserService(context: Context, uid: Int, enabled: Boolean): Boolean {
        val binder = getOrBindService(context) ?: return false
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ShizukuXmsfFirewallService.DESCRIPTOR)
                data.writeInt(uid)
                data.writeInt(if (enabled) 1 else 0)
                check(binder.transact(ShizukuXmsfFirewallService.SET_XMSF_NETWORK, data, reply, 0)) {
                    "ShizukuXmsfFirewallService transaction rejected"
                }
                reply.readException()
                true
            } finally {
                data.recycle()
                reply.recycle()
            }
        }.onFailure {
            Log.w(TAG, "UserService XMSF toggle failed (enabled=$enabled): ${it.message}")
            clearCachedService()
        }.getOrDefault(false)
    }

    private suspend fun getOrBindService(context: Context): IBinder? {
        cachedBinder?.takeIf { it.isBinderAlive }?.let { return it }
        return serviceBindMutex.withLock {
            cachedBinder?.takeIf { it.isBinderAlive }?.let { return@withLock it }
            clearCachedService()
            if (!isReady()) return@withLock null
            withContext(Dispatchers.Main.immediate) {
                val args = Shizuku.UserServiceArgs(
                    ComponentName(context, ShizukuXmsfFirewallService::class.java)
                )
                    .tag("hyper_island_xmsf")
                    .processNameSuffix("hyper_island_xmsf")
                    .daemon(false)
                var conn: ServiceConnection? = null
                val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                    suspendCancellableCoroutine<IBinder?> { cont ->
                        val callback = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                                cachedBinder = service
                                if (cont.isActive) cont.resume(service)
                            }

                            override fun onServiceDisconnected(name: ComponentName?) {
                                cachedBinder = null
                            }
                        }
                        conn = callback
                        cachedArgs = args
                        cachedConnection = callback
                        runCatching { Shizuku.bindUserService(args, callback) }
                            .onFailure {
                                if (cont.isActive) cont.resume(null)
                            }
                    }
                }
                if (bound == null) {
                    conn?.let { runCatching { Shizuku.unbindUserService(args, it, true) } }
                    cachedArgs = null
                    cachedConnection = null
                    cachedBinder = null
                }
                bound
            }
        }
    }

    private fun clearCachedService() {
        val args = cachedArgs
        val conn = cachedConnection
        cachedBinder = null
        cachedArgs = null
        cachedConnection = null
        if (args != null && conn != null) {
            runCatching { Shizuku.unbindUserService(args, conn, true) }
        }
    }

    private fun invokeViaHookedBinder(uid: Int, enabled: Boolean) {
        val rule = if (enabled) 0 else 2
        val backends = listOf(
            Context.CONNECTIVITY_SERVICE to "android.net.IConnectivityManager\$Stub",
            "network_management" to "android.os.INetworkManagementService\$Stub"
        )
        var lastError: Throwable? = null
        for ((serviceName, stubClassName) in backends) {
            try {
                val raw = SystemServiceHelper.getSystemService(serviceName)
                    ?: throw IllegalStateException("$serviceName binder unavailable")
                val wrapped: IBinder = ShizukuBinderWrapper(raw)
                val stubClass = Class.forName(stubClassName)
                val service = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                    ?: throw IllegalStateException("$stubClassName.asInterface returned null")
                if (!enabled) {
                    invokeMethod(service, listOf("setFirewallChainEnabled"), OEM_DENY_CHAIN, true)
                }
                invokeMethod(service, listOf("setUidFirewallRule", "setFirewallUidRule"), OEM_DENY_CHAIN, uid, rule)
                return
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("No firewall backend available")
    }

    private fun invokeMethod(target: Any, names: List<String>, vararg args: Any) {
        val methods = target.javaClass.methods.filter { it.name in names && it.parameterCount == args.size }
        if (methods.isEmpty()) throw NoSuchMethodException("Missing ${names.joinToString()}")
        var lastError: Throwable? = null
        for (method in methods) {
            try {
                method.isAccessible = true
                try {
                    method.invoke(target, *args)
                } catch (e: InvocationTargetException) {
                    throw e.targetException ?: e
                }
                return
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: NoSuchMethodException("No matching method for ${names.joinToString()}")
    }
}
