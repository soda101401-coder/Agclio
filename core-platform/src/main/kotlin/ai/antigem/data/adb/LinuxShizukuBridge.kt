package ai.antigem.data.adb

import ai.antigem.data.local.LinuxGuestBin
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.preferences.AuthPreferences
import android.app.Application
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private const val FS_SOCKET_NAME = ".shizuku.sock"
    private val busy = AtomicBoolean()
    private val lifecycleLock = Mutex()
    private val reconcileTick = MutableStateFlow(0L)
    @Volatile private var server: LocalServerSocket? = null
    private val fsSockets = mutableListOf<Triple<LocalSocket, LocalServerSocket, File>>()
    @Volatile private var shellSession: ShizukuUserServiceSession? = null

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
            }.distinctUntilChanged().combine(reconcileTick) { allowed, _ -> allowed }.collect { allowed ->
                reconcile(allowed)
            }
        }
    }

    private suspend fun reconcile(allowed: Boolean) = lifecycleLock.withLock {
        if (!allowed) {
            stop()
            failed.value = false
            return
        }
        if (server != null && listening.value) {
            failed.value = false
            return
        }
        stop()
        failed.value = false
        if (runCatching { start() }.isFailure) {
            // Brief retry when the previous abstract socket is still releasing (e.g. EADDRINUSE).
            delay(250)
            if (runCatching { start() }.isFailure) failed.value = true
        }
    }

    fun refresh() {
        service.value = ShizukuAutomation.status()
        reconcileTick.update { it + 1 }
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
        // Crest-Chroot isolates abstract UNIX sockets from the Android host, so also bind a
        // 0600 filesystem socket inside each shared guest-bin directory (still AF_UNIX + UID-checked).
        val secondary = mutableListOf<LocalServerSocket>()
        for (distro in LinuxTerminalRuntime.entries) {
            val sockFile = File(LinuxGuestBin.directory(app, distro), FS_SOCKET_NAME)
            if (sockFile.absolutePath.toByteArray().size > 100) continue
            runCatching {
                sockFile.delete()
                val holder = LocalSocket(LocalSocket.SOCKET_STREAM)
                holder.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                Os.chmod(sockFile.absolutePath, 0x180)
                val fsListener = LocalServerSocket(holder.fileDescriptor)
                synchronized(fsSockets) { fsSockets.add(Triple(holder, fsListener, sockFile)) }
                secondary.add(fsListener)
            }
        }
        shellSession = ShizukuUserServiceSession(app, ShizukuShellService::class.java, "linux_shell")
        listening.value = true
        secondary.forEach { fsListener -> launchAcceptLoop(listener, fsListener, uid, isPrimary = false) }
        launchAcceptLoop(listener, listener, uid, isPrimary = true)
    }

    private fun launchAcceptLoop(
        primary: LocalServerSocket,
        accepting: LocalServerSocket,
        uid: Int,
        isPrimary: Boolean,
    ) {
        scope.launch {
            try {
                while (allowed(primary)) {
                    val socket = accepting.accept()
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
                            socket.use { handle(primary, it) }
                        } catch (_: IOException) {
                            // A guest can close the connection before sending a request.
                        } finally {
                            busy.set(false)
                        }
                    }
                }
            } catch (_: Exception) {
                if (isPrimary && server === primary) failed.value = true
            } finally {
                val unexpectedDrop = isPrimary && allowed(primary)
                if (isPrimary && server === primary) {
                    server = null
                    listening.value = false
                }
                runCatching { accepting.close() }
                if (unexpectedDrop) {
                    delay(1_500)
                    refresh()
                }
            }
        }
    }

    private suspend fun stop() {
        val listener = server
        server = null
        listening.value = false
        if (listener != null) {
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
        }
        val toClose = synchronized(fsSockets) { fsSockets.toList().also { fsSockets.clear() } }
        toClose.forEach { (holder, fsListener, file) ->
            runCatching { Os.shutdown(fsListener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { fsListener.close() }
            runCatching { holder.close() }
            runCatching { file.delete() }
        }
        val session = shellSession
        shellSession = null
        session?.close()
    }

    private suspend fun handle(listener: LocalServerSocket, socket: LocalSocket) {
        socket.soTimeout = 5000
        val output = ShellOutput(socket)
        try {
            val input = DataInputStream(socket.inputStream)
            val size = input.readInt()
            require(size in 1..ShizukuShellService.MAX_COMMAND)
            val command = ByteArray(size).also { input.readFully(it) }.decodeToString(throwOnInvalidSequence = true)
            check(allowed(listener)) { "Shizuku bridge stopped" }
            val session = shellSession ?: error("Shizuku bridge stopped")
            val exitCode = session.use { binder ->
                check(allowed(listener)) { "Shizuku bridge stopped" }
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
private class ShellOutput(socket: LocalSocket) : ShellCallback() {
    private val stream = DataOutputStream(socket.outputStream)
    private var finished = false

    @Synchronized override fun write(channel: Int, bytes: ByteArray) {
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
