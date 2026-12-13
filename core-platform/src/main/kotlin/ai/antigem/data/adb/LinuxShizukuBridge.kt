package ai.antigem.data.adb

import ai.antigem.data.local.LinuxGuestBin
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.preferences.AuthPreferences
import android.app.Application
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Local app UID only. No Internet socket, ADB tunnel, MCP endpoint or accessibility dependency. */
object LinuxShizukuBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val optedIn = MutableStateFlow(false)
    private val service = MutableStateFlow(ShizukuAutomation.Status.STOPPED)
    private val listening = MutableStateFlow(false)
    private val failed = MutableStateFlow(false)
    val enabled = optedIn.asStateFlow()
    val status = service.asStateFlow()
    val ready = listening.asStateFlow()
    val unavailable = failed.asStateFlow()
    private lateinit var app: Application
    private val prefs get() = app.getSharedPreferences("linux_shizuku", 0)
    private val busy = AtomicBoolean()
    @Volatile private var server: LocalServerSocket? = null

    fun attach(application: Application) {
        app = application
        optedIn.value = prefs.getBoolean("enabled", false)
        Shizuku.addBinderReceivedListenerSticky { refresh() }
        Shizuku.addBinderDeadListener { service.value = ShizukuAutomation.Status.STOPPED }
        Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
        val remoteMode = AuthPreferences.getInstance(app).observeRemoteMode()
        scope.launch {
            combine(optedIn, service, remoteMode) { on, state, remote ->
                on && !remote && state == ShizukuAutomation.Status.READY
            }.collect { allowed ->
                stop()
                failed.value = false
                if (allowed) runCatching { start() }.onFailure { failed.value = true }
            }
        }
    }

    fun refresh() {
        service.value = ShizukuAutomation.status()
    }

    fun setEnabled(value: Boolean) {
        optedIn.value = value
        prefs.edit().putBoolean("enabled", value).apply()
        refresh()
    }

    private fun allowed(listener: LocalServerSocket) =
        server === listener && optedIn.value && !AuthPreferences.currentRemoteMode &&
            service.value == ShizukuAutomation.Status.READY

    private fun start() {
        val uid = Process.myUid()
        val client = app.assets.open("linux/shizuku").bufferedReader().use { it.readText() }
            .replace("@APP_UID@", uid.toString()).toByteArray()
        for (distro in LinuxTerminalRuntime.entries) {
            LinuxGuestBin.install(LinuxGuestBin.directory(app, distro), "shizuku", client)
        }
        val listener = LocalServerSocket("agclio.shizuku.v1.$uid")
        server = listener
        listening.value = true
        scope.launch {
            try {
                while (allowed(listener)) {
                    val socket = listener.accept()
                    if (runCatching { socket.peerCredentials.uid }.getOrNull() != uid) {
                        socket.close()
                        continue
                    }
                    if (!busy.compareAndSet(false, true)) {
                        socket.use { runCatching { ShellOutput(it).failure("Another Shizuku command is running") } }
                        continue
                    }
                    scope.launch {
                        try {
                            socket.use { handle(listener, it) }
                        } catch (_: IOException) {
                            // A guest can close the connection before sending a request.
                        } finally {
                            busy.set(false)
                        }
                    }
                }
            } catch (_: Exception) {
                if (server === listener) failed.value = true
            } finally {
                if (server === listener) listening.value = false
                runCatching { listener.close() }
            }
        }
    }

    private fun stop() {
        val listener = server ?: return
        server = null
        listening.value = false
        runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { listener.close() }
    }

    private suspend fun handle(listener: LocalServerSocket, socket: LocalSocket) {
        socket.soTimeout = 5000
        val output = ShellOutput(socket)
        try {
            val input = DataInputStream(socket.inputStream)
            val size = input.readInt()
            require(size in 1..ShizukuShellService.MAX_COMMAND)
            val command = ByteArray(size).also { input.readFully(it) }.decodeToString(throwOnInvalidSequence = true)
            check(allowed(listener))
            val exitCode = ShizukuAutomation.withService(app, ShizukuShellService::class.java, "linux_shell") { binder ->
                check(allowed(listener))
                output.run(binder, command)
            }
            output.finish(exitCode)
        } catch (error: Exception) {
            runCatching { output.failure(error.message ?: "Shizuku unavailable") }
            refresh()
        }
    }
}

/** Small synchronous Binder chunks apply backpressure and preserve binary stdout/stderr. */
private class ShellOutput(socket: LocalSocket) : Binder() {
    private val stream = DataOutputStream(socket.outputStream)
    private var finished = false

    fun run(service: IBinder, command: String): Int {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken(ShizukuShellService.DESCRIPTOR)
            request.writeString(command)
            request.writeStrongBinder(this)
            check(service.transact(ShizukuShellService.EXEC, request, reply, 0))
            reply.readException()
            return reply.readInt()
        } finally {
            request.recycle()
            reply.recycle()
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != ShizukuShellService.STDOUT && code != ShizukuShellService.STDERR)
            return super.onTransact(code, data, reply, flags)
        if (getCallingUid() != ShizukuShellService.SHELL_UID) throw SecurityException("Invalid shell sender")
        data.enforceInterface(ShizukuShellService.DESCRIPTOR)
        write(code, checkNotNull(data.createByteArray()))
        reply?.writeNoException()
        return true
    }

    @Synchronized private fun write(channel: Int, bytes: ByteArray) {
        check(!finished && bytes.size in 1..ShizukuShellService.MAX_COMMAND)
        stream.writeByte(channel)
        stream.writeInt(bytes.size)
        stream.write(bytes)
    }

    @Synchronized fun finish(code: Int) {
        finished = true
        stream.writeByte(0)
        stream.writeInt(code)
    }

    fun failure(message: String) {
        write(ShizukuShellService.STDERR, (message.take(1024) + "\n").toByteArray())
        finish(125)
    }
}
