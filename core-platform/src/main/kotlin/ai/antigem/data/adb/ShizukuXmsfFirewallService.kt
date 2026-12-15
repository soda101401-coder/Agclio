package ai.antigem.data.adb

import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Shizuku-hosted privileged service that temporarily toggles firewall networking for
 * com.xiaomi.xmsf so HyperOS CN ROMs accept native miui.focus.* Super Island payloads
 * without requiring root.
 */
class ShizukuXmsfFirewallService(context: Context) : Binder() {
    private val appUid = context.applicationInfo.uid

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != SET_XMSF_NETWORK && code != DESTROY) return super.onTransact(code, data, reply, flags)
        val caller = getCallingUid()
        val myUid = Process.myUid()
        if (code == DESTROY) {
            if (caller == 2000 || caller == 0 || caller == appUid) exitProcess(0)
            throw SecurityException("Invalid Shizuku service caller")
        }
        data.enforceInterface(DESCRIPTOR)
        checkNotNull(reply)
        if (caller != appUid || (myUid != 2000 && myUid != 0)) {
            throw SecurityException("Invalid Shizuku firewall caller or service identity")
        }
        val targetUid = data.readInt()
        val enabled = data.readInt() != 0
        synchronized(this) {
            val resultRef = AtomicReference<Result<Unit>?>(null)
            val latch = CountDownLatch(1)
            workerHandler.post {
                resultRef.set(runCatching { applyFirewallRule(targetUid, enabled) })
                latch.countDown()
            }
            if (!latch.await(OP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                reply.writeException(IllegalStateException("Timed out updating XMSF firewall rule"))
                return true
            }
            val result = resultRef.get()
            if (result != null && result.isSuccess) {
                reply.writeNoException()
            } else {
                val message = result?.exceptionOrNull()?.message ?: "Failed to update XMSF firewall rule"
                reply.writeException(IllegalStateException(message))
            }
        }
        return true
    }

    private fun applyFirewallRule(uid: Int, enabled: Boolean) {
        val rule = if (enabled) 0 else 2
        val failures = mutableListOf<String>()
        for ((serviceName, stubClassName) in BACKENDS) {
            try {
                val service = getSystemServiceInterface(serviceName, stubClassName)
                if (!enabled) {
                    invokeResilient(service, listOf("setFirewallChainEnabled"), OEM_DENY_CHAIN, true)
                }
                invokeResilient(service, listOf("setUidFirewallRule", "setFirewallUidRule"), OEM_DENY_CHAIN, uid, rule)
                return
            } catch (t: Throwable) {
                failures += "$serviceName: ${t.message}"
            }
        }
        throw IllegalStateException("No compatible firewall backend (${failures.joinToString("; ")})")
    }

    private fun getSystemServiceInterface(serviceName: String, stubClassName: String): Any {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, serviceName) as? IBinder
            ?: throw IllegalStateException("$serviceName binder unavailable")
        val stubClass = Class.forName(stubClassName)
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        return asInterface.invoke(null, binder)
            ?: throw IllegalStateException("$stubClassName.asInterface returned null")
    }

    private fun invokeResilient(target: Any, methodNames: List<String>, vararg args: Any) {
        val candidates = target.javaClass.methods.filter {
            it.name in methodNames && it.parameterCount == args.size
        }
        if (candidates.isEmpty()) {
            throw NoSuchMethodException("Missing ${methodNames.joinToString()} on ${target.javaClass.name}")
        }
        var lastError: Throwable? = null
        for (method in candidates) {
            try {
                method.isAccessible = true
                val adapted = Array(args.size) { index ->
                    val arg = args[index]
                    when (val expected = method.parameterTypes[index]) {
                        Int::class.javaPrimitiveType -> when (arg) {
                            is Int -> arg
                            is Boolean -> if (arg) 1 else 0
                            is Number -> arg.toInt()
                            else -> throw IllegalArgumentException("Unsupported int arg: $arg")
                        }
                        Boolean::class.javaPrimitiveType -> when (arg) {
                            is Boolean -> arg
                            is Number -> arg.toInt() != 0
                            else -> throw IllegalArgumentException("Unsupported boolean arg: $arg")
                        }
                        else -> if (expected.isInstance(arg)) arg
                        else throw IllegalArgumentException("Arg $arg does not match ${expected.name}")
                    }
                }
                try {
                    method.invoke(target, *adapted)
                } catch (e: InvocationTargetException) {
                    throw e.targetException ?: e
                }
                return
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: NoSuchMethodException("No matching overload for ${methodNames.joinToString()}")
    }

    companion object {
        const val DESCRIPTOR = "ai.antigem.data.adb.ShizukuXmsfFirewallService"
        const val SET_XMSF_NETWORK = IBinder.FIRST_CALL_TRANSACTION
        private const val DESTROY = 16777115
        private const val OEM_DENY_CHAIN = 9
        private const val OP_TIMEOUT_MS = 3000L
        private val BACKENDS = listOf(
            "connectivity" to "android.net.IConnectivityManager\$Stub",
            "network_management" to "android.os.INetworkManagementService\$Stub"
        )
        private val workerThread: HandlerThread by lazy {
            HandlerThread("ShizukuXmsfWorker").apply { start() }
        }
        private val workerHandler: Handler by lazy { Handler(workerThread.looper) }
    }
}
