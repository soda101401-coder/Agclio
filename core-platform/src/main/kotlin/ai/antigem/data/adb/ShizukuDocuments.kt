package ai.antigem.data.adb

import ai.antigem.data.local.ChatDocumentRequired
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import kotlin.system.exitProcess

/** Copies only the Android document from an explicit chat action. No command or directory interface. */
object ShizukuDocuments {
    private val copying = Mutex()

    suspend fun copySelectedFile(context: Context, request: ChatDocumentRequired, isCurrent: () -> Boolean): File? = copying.withLock {
        val path = request.phonePath ?: return@withLock null
        val jobContext = currentCoroutineContext()
        if (!isCurrent() || ShizukuAutomation.status() != ShizukuAutomation.Status.READY) return@withLock null
        var dir: File? = null
        var keep = false
        try {
            val file = ShizukuAutomation.withService(context, ShizukuDocumentService::class.java, "document") { binder ->
                jobContext.ensureActive()
                if (!isCurrent()) return@withService null
                val descriptor = ShizukuDocumentService.open(binder, path) ?: return@withService null
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                    val cache = File(context.cacheDir, "explorer_open")
                    check(cache.isDirectory || cache.mkdirs())
                    val destination = Files.createTempDirectory(cache.toPath(), "document-").toFile()
                    dir = destination
                    File(destination, File(path).name).also { output ->
                        output.outputStream().use { out ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                jobContext.ensureActive()
                                if (!isCurrent()) return@withService null
                                val count = input.read(buffer)
                                if (count < 0) break
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                }
            }
            keep = file != null && isCurrent()
            if (keep) file else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // The original Android document picker remains available.
        } finally {
            if (!keep) dir?.deleteRecursively()
        }
    }
}

/** Same permission and owner as the other non-daemon Shizuku UserServices. */
class ShizukuDocumentService(context: Context) : Binder() {
    private val owner = context.applicationInfo.uid

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY && (getCallingUid() == owner || getCallingUid() == SHELL_UID)) exitProcess(0)
        if (code != OPEN || reply == null) return super.onTransact(code, data, reply, flags)
        if (getCallingUid() != owner || Process.myUid() != SHELL_UID) throw SecurityException("Invalid document caller")
        data.enforceInterface(DESCRIPTOR)
        val path = data.readString()?.let(::File)
        val descriptor = path?.let { runCatching { openRegular(it) }.getOrNull() }
        descriptor.use {
            reply.writeNoException()
            reply.writeTypedObject(it, 0)
        }
        return true
    }

    private fun openRegular(file: File): ParcelFileDescriptor? {
        if (!file.isAbsolute || file.canonicalPath != file.path) return null
        val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or
            OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
        try {
            if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) return null
            val result = ParcelFileDescriptor.dup(fd)
            try {
                if (File(Os.readlink("/proc/self/fd/${result.fd}")).canonicalPath == file.path) return result
            } catch (_: Exception) {
                // A moved or inaccessible target must not become a different document.
            }
            result.close()
            return null
        } finally {
            Os.close(fd)
        }
    }

    companion object {
        private const val DESCRIPTOR = "ai.antigem.data.adb.ShizukuDocumentService"
        private const val OPEN = IBinder.FIRST_CALL_TRANSACTION
        private const val DESTROY = 16777115
        private const val SHELL_UID = 2000

        internal fun open(binder: IBinder, path: String): ParcelFileDescriptor? {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                if (!binder.transact(OPEN, data, reply, 0)) return null
                reply.readException()
                reply.readTypedObject(ParcelFileDescriptor.CREATOR)
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }
}
