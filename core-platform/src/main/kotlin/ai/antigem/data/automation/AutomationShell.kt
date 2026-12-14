package ai.antigem.data.automation

import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.adb.ShellCallback
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.adb.ShizukuShellService
import android.content.Context
import java.io.ByteArrayOutputStream

/** Independent opt-in. Never replay a dispatched command on another transport. */
internal object AutomationShell {
    data class Reply(val code: Int, val output: String)

    fun ready() = AutomationControl.status.value.shell && ShizukuAutomation.status() == ShizukuAutomation.Status.READY

    suspend fun run(context: Context, command: String, seconds: Int = 30): Reply? {
        if (!ready()) {
            val device = AdbConnectManager.ensureConnected() ?: return null
            check(AutomationControl.status.value.state == AutomationControl.State.READY)
            val result = AdbConnectManager.deviceShell(device, command, seconds)
            return Reply(result.exitCode, result.output)
        }
        require(command.isNotBlank() && '\u0000' !in command)
        val limit = seconds.coerceIn(1, 60)
        val script = if (limit == 60) command else
            "exec /system/bin/timeout -k 2 $limit /system/bin/sh -c ${AdbConnectManager.shellQuote(command)}"
        require(script.toByteArray().size <= ShizukuShellService.MAX_COMMAND)
        return ShizukuAutomation.withService(context.applicationContext, ShizukuShellService::class.java, "automation_shell") { service ->
            check(ready() && AutomationControl.status.value.state == AutomationControl.State.READY)
            val output = ByteArrayOutputStream()
            val callback = object : ShellCallback() {
                @Synchronized override fun write(channel: Int, bytes: ByteArray) {
                    output.write(bytes, 0, minOf(bytes.size, 256 * 1024 - output.size()))
                }
            }
            val code = callback.run(service, script)
            Reply(code, output.toString("UTF-8"))
        }
    }
}
