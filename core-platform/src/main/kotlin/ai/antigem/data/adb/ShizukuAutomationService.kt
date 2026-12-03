package ai.antigem.data.adb

import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import ai.antigem.data.automation.AutomationAccessibilityService
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** One operation in the Shizuku shell process. The caller cannot supply settings keys or commands. */
class ShizukuAutomationService(context: Context) : Binder() {
    private val uid = context.applicationInfo.uid
    private val component = ComponentName(context, AutomationAccessibilityService::class.java).flattenToString()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != ENABLE && code != DESTROY) return super.onTransact(code, data, reply, flags)
        val caller = getCallingUid()
        if (code == DESTROY) {
            if (caller == 2000 || caller == uid) exitProcess(0)
            throw SecurityException("Invalid Shizuku service caller")
        }
        data.enforceInterface(DESCRIPTOR)
        checkNotNull(reply)
        if (caller != uid || android.os.Process.myUid() != 2000) {
            throw SecurityException("Invalid Shizuku automation caller or service identity")
        }
        synchronized(this) {
            try {
                val services = settings("get", "enabled_accessibility_services").trim().split(':')
                    .filter { it.isNotBlank() && it != "null" }.toMutableList()
                if (services.none { it.equals(component, ignoreCase = true) }) services += component
                settings("put", "enabled_accessibility_services", services.joinToString(":"))
                settings("put", "accessibility_enabled", "1")
                reply.writeNoException()
            } catch (error: Exception) {
                reply.writeException(IllegalStateException(error.message ?: "无法开启无障碍服务。"))
            }
        }
        return true
    }

    private fun settings(vararg args: String): String {
        // Android UIDs encode the user in blocks of 100,000.
        val process = ProcessBuilder(
            "/system/bin/settings", "--user", (uid / 100_000).toString(), args[0], "secure", *args.drop(1).toTypedArray()
        ).redirectErrorStream(true).start()
        try {
            check(process.waitFor(3, TimeUnit.SECONDS)) { "读取或写入 Android 无障碍设置超时。" }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.exitValue() == 0) { output.trim().ifBlank { "Android 拒绝修改无障碍设置。" } }
            return output
        } finally {
            process.destroyForcibly()
        }
    }

    companion object {
        const val DESCRIPTOR = "ai.antigem.data.adb.ShizukuAutomationService"
        const val ENABLE = IBinder.FIRST_CALL_TRANSACTION
        private const val DESTROY = 16777115
    }
}
