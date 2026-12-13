package ai.antigem.data.adb

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** A non-daemon Shizuku UserService. Never exported as an Android service. */
class ShizukuShellService(context: Context) : Binder() {
    private val owner = context.applicationInfo.uid

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != EXEC && code != DESTROY) return super.onTransact(code, data, reply, flags)
        val caller = getCallingUid()
        if (code == DESTROY && (caller == owner || caller == SHELL_UID)) {
            // Let the timeout supervisor enforce its deadline even if the client dies.
            exitProcess(0)
        }
        if (code != EXEC || caller != owner || Process.myUid() != SHELL_UID) {
            throw SecurityException("Invalid Shizuku shell identity")
        }
        data.enforceInterface(DESCRIPTOR)
        val command = checkNotNull(data.readString())
        require(command.isNotBlank() && '\u0000' !in command && command.toByteArray().size <= MAX_COMMAND)
        val output = checkNotNull(data.readStrongBinder())
        checkNotNull(reply)
        val result = synchronized(this) { execute(command, output) }
        reply.writeNoException()
        reply.writeInt(result)
        return true
    }

    private fun execute(command: String, output: IBinder): Int {
        // Never inherit guest PATH, LD_PRELOAD or the app's agent credentials.
        val process = ProcessBuilder("/system/bin/timeout", "-k", "2", "60", "/system/bin/sh", "-c", command)
            .directory(File("/data/local/tmp")).apply {
                environment().apply {
                    remove("CLASSPATH")
                    remove("LD_PRELOAD")
                    put("HOME", "/data/local/tmp")
                    put("TMPDIR", "/data/local/tmp")
                    put("PATH", "/product/bin:/apex/com.android.runtime/bin:/system_ext/bin:/system/bin:/system/xbin:/vendor/bin")
                }
            }.start()
        val failed = AtomicBoolean()
        fun pump(stream: InputStream, channel: Int) = thread(isDaemon = true) {
            try {
                stream.use {
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = it.read(buffer)
                        if (n < 0) break
                        val data = Parcel.obtain()
                        val reply = Parcel.obtain()
                        try {
                            data.writeInterfaceToken(DESCRIPTOR)
                            data.writeByteArray(buffer, 0, n)
                            check(output.transact(channel, data, reply, 0))
                            reply.readException()
                        } finally {
                            data.recycle()
                            reply.recycle()
                        }
                    }
                }
            } catch (_: Exception) {
                failed.set(true)
                // Closing the pipe stops writers. Keep the timeout supervisor alive.
            }
        }
        try {
            process.outputStream.close()
            val stdout = pump(process.inputStream, STDOUT)
            val stderr = pump(process.errorStream, STDERR)
            if (!process.waitFor(65, TimeUnit.SECONDS)) return 124
            stdout.join(2000)
            stderr.join(2000)
            if (failed.get() || stdout.isAlive || stderr.isAlive) return 125
            return process.exitValue()
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    internal companion object {
        const val SHELL_UID = 2000
        const val DESCRIPTOR = "ai.antigem.data.adb.ShizukuShellService"
        const val EXEC = IBinder.FIRST_CALL_TRANSACTION
        const val STDOUT = 1
        const val STDERR = 2
        const val MAX_COMMAND = 64 * 1024
        private const val DESTROY = 16777115
    }
}
