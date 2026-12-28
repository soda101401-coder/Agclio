package com.agclio.data.automation

import com.agclio.data.adb.AdbConnectManager
import com.agclio.data.adb.ShellCallback
import com.agclio.data.adb.ShizukuAutomation
import com.agclio.data.adb.ShizukuShellService
import com.agclio.data.adb.ShizukuUserServiceSession
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream

/** Independent opt-in. Never replay a dispatched command on another transport. */
internal object AutomationShell {
    data class Reply(val code: Int, val output: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = Mutex()
    private var session: ShizukuUserServiceSession? = null

    fun ready() = AutomationControl.status.value.shell && ShizukuAutomation.status() == ShizukuAutomation.Status.READY

    fun release() {
        scope.launch { close() }
    }

    private suspend fun close() = lifecycle.withLock {
        val previous = session
        session = null
        previous?.close()
    }

    suspend fun run(context: Context, command: String, seconds: Int = 30, admitted: (() -> Boolean)? = null): Reply? {
        check(admitted?.invoke() != false) { "Tool authorization changed" }
        if (!ready()) {
            close()
            val device = AdbConnectManager.ensureConnected() ?: return null
            check(AutomationControl.status.value.state == AutomationControl.State.READY && admitted?.invoke() != false)
            val result = AdbConnectManager.deviceShell(device, command, seconds)
            return Reply(result.exitCode, result.output)
        }
        require(command.isNotBlank() && '\u0000' !in command)
        val limit = seconds.coerceIn(1, 60)
        val script = if (limit == 60) command else
            "exec /system/bin/timeout -k 2 $limit /system/bin/sh -c ${AdbConnectManager.shellQuote(command)}"
        require(script.toByteArray().size <= ShizukuShellService.MAX_COMMAND)
        return lifecycle.withLock {
            val active = session ?: ShizukuUserServiceSession(
                context.applicationContext,
                ShizukuShellService::class.java,
                "automation_shell",
            ).also { session = it }
            active.use { service ->
                check(ready() && AutomationControl.status.value.state == AutomationControl.State.READY && admitted?.invoke() != false)
                val output = ByteArrayOutputStream()
                val callback = object : ShellCallback() {
                    @Synchronized override fun write(channel: Int, bytes: ByteArray) {
                        output.write(bytes, 0, minOf(bytes.size, 256 * 1024 - output.size()))
                    }
                }
                check(admitted?.invoke() != false) { "Tool authorization changed" }
                val code = callback.run(service, script)
                Reply(code, output.toString("UTF-8"))
            }
        }
    }
}
