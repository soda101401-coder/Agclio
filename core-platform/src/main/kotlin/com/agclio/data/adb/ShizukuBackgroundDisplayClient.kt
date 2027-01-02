package com.agclio.data.adb

import android.content.ComponentName
import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One local user-service owner and one native display. Never rebind or replay a dispatched launch. */
internal class ShizukuBackgroundDisplayClient(
    context: Context,
    private val onLost: () -> Unit,
) {
    private val session = ShizukuUserServiceSession(context, ShizukuBackgroundDisplayService::class.java, "background_display", serviceVersion = 5)
    private val owner = DisplayAudioJournal(context)
    private val death = IBinder.DeathRecipient { onLost() }
    @Volatile private var remote: IBinder? = null

    fun isAlive(): Boolean = remote?.isBinderAlive == true

    suspend fun create(surface: Surface, width: Int, height: Int, density: Int, muteAudio: Boolean = false): Int =
        session.use { binder ->
            remote = binder
            binder.linkToDeath(death, 0)
            call(binder, ShizukuBackgroundDisplayService.CREATE, {
                writeTypedObject(surface, 0)
                writeInt(width)
                writeInt(height)
                writeInt(density)
                writeInt(if (muteAudio) 1 else 0)
            }) { readInt() }
        }

    suspend fun resumeTask(displayId: Int, target: ComponentName): Boolean = withContext(Dispatchers.IO) {
        check(ShizukuAutomation.status() == ShizukuAutomation.Status.READY) { "Shizuku authorization ended." }
        val binder = requireNotNull(remote?.takeIf { it.isBinderAlive }) { "Independent display service disconnected." }
        call(binder, ShizukuBackgroundDisplayService.RESUME, {
            writeInt(displayId)
            writeTypedObject(target, 0)
        }) {
            taskResumeReceipt(if (dataAvail() == Int.SIZE_BYTES) readInt() else null)
        }
    }

    suspend fun key(displayId: Int, keyCode: Int) = withContext(Dispatchers.IO) {
        check(ShizukuAutomation.status() == ShizukuAutomation.Status.READY) { "Shizuku authorization ended." }
        val binder = requireNotNull(remote?.takeIf { it.isBinderAlive }) { "Independent display service disconnected." }
        call(binder, ShizukuBackgroundDisplayService.KEY, {
            writeInt(displayId)
            writeInt(keyCode)
        }) { Unit }
    }

    suspend fun tap(displayId: Int, x: Float, y: Float, longPress: Boolean, doubleTap: Boolean): Boolean = withContext(Dispatchers.IO) {
        check(ShizukuAutomation.status() == ShizukuAutomation.Status.READY) { "Shizuku authorization ended." }
        val binder = requireNotNull(remote?.takeIf { it.isBinderAlive }) { "Independent display service disconnected." }
        call(binder, ShizukuBackgroundDisplayService.TAP, {
            writeInt(displayId)
            writeFloat(x)
            writeFloat(y)
            writeInt(if (longPress) 1 else 0)
            writeInt(if (doubleTap) 1 else 0)
        }) {
            touchDispatchReceipt(if (dataAvail() == Int.SIZE_BYTES) readInt() else null)
        }
    }

    suspend fun swipe(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = withContext(Dispatchers.IO) {
        check(ShizukuAutomation.status() == ShizukuAutomation.Status.READY) { "Shizuku authorization ended." }
        val binder = requireNotNull(remote?.takeIf { it.isBinderAlive }) { "Independent display service disconnected." }
        call(binder, ShizukuBackgroundDisplayService.SWIPE, {
            writeInt(displayId)
            writeFloat(x1)
            writeFloat(y1)
            writeFloat(x2)
            writeFloat(y2)
            writeLong(durationMs)
        }) {
            touchDispatchReceipt(if (dataAvail() == Int.SIZE_BYTES) readInt() else null)
        }
    }

    suspend fun setMute(displayId: Int, enabled: Boolean, packageName: String = "") = withContext(Dispatchers.IO) {
        if (ShizukuAutomation.status() != ShizukuAutomation.Status.READY) return@withContext
        val binder = remote?.takeIf { it.isBinderAlive } ?: return@withContext
        call(binder, ShizukuBackgroundDisplayService.MUTE, {
            writeInt(displayId)
            writeInt(if (enabled) 1 else 0)
            writeString(packageName)
        }) { Unit }
    }

    suspend fun foregroundChanged(displayId: Int, packageName: String) = withContext(Dispatchers.IO) {
        val binder = remote?.takeIf { it.isBinderAlive } ?: return@withContext
        call(binder, ShizukuBackgroundDisplayService.FOREGROUND, { writeInt(displayId); writeString(packageName) }) { Unit }
    }

    suspend fun recover() = session.use { binder ->
        call(binder, ShizukuBackgroundDisplayService.RECOVER, {}) { Unit }
    }

    suspend fun close() = withContext(NonCancellable) {
        val binder = remote
        remote = null
        withContext(Dispatchers.IO) {
            if (binder != null) {
                runCatching {
                    if (binder.isBinderAlive) call(binder, ShizukuBackgroundDisplayService.CLOSE, {}) { Unit }
                }
                runCatching { binder.unlinkToDeath(death, 0) }
            }
        }
        session.close()
    }

    private fun <T> call(
        binder: IBinder, code: Int, input: Parcel.() -> Unit, output: Parcel.() -> T,
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuBackgroundDisplayService.DESCRIPTOR)
            data.writeStrongBinder(owner)
            data.input()
            check(binder.transact(code, data, reply, 0)) { "Independent display service unavailable." }
            reply.readException()
            return reply.output()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}

/** Only an explicit miss permits a fresh dispatch. */
internal fun taskResumeReceipt(value: Int?): Boolean = when (value) {
    0 -> false
    1 -> true
    else -> error("Missing or invalid task resume receipt. Do not replay.")
}

/** Only an explicit pre-dispatch refusal (0) permits fallback to accessibility gestures. */
internal fun touchDispatchReceipt(value: Int?): Boolean = when (value) {
    0 -> false
    1 -> true
    else -> error("Missing or invalid touch dispatch receipt. Do not replay.")
}
