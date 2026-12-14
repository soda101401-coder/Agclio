package ai.antigem.data.adb

import android.os.Binder
import android.os.IBinder
import android.os.Parcel

internal abstract class ShellCallback : Binder() {
    protected abstract fun write(channel: Int, bytes: ByteArray)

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
}
