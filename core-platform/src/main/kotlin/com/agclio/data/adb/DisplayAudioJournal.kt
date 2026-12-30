package com.agclio.data.adb

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel

/** APP-owned callbacks for the existing display owner; only the authorized shell may query them. */
internal class DisplayAudioJournal(context: Context) : Binder() {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("display_audio_recovery", Context.MODE_PRIVATE)
    fun pending(): Boolean = prefs.getString(KEY, "").orEmpty().isNotEmpty()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != READ && code != WRITE && code != READ_UNLOCKED) return super.onTransact(code, data, reply, flags)
        check(getCallingUid() == 2000)
        data.enforceInterface(DESCRIPTOR)
        val result = requireNotNull(reply)
        when (code) {
            READ -> { result.writeNoException(); result.writeString(prefs.getString(KEY, "")) }
            READ_UNLOCKED -> {
                // This is the real application process, not the shell app_process.
                val identity = clearCallingIdentity()
                val unlocked = try { ShizukuBackgroundDisplayService.isUnlocked(app) }
                    finally { restoreCallingIdentity(identity) }
                result.writeNoException()
                result.writeInt(if (unlocked) 1 else 0)
            }
            WRITE -> {
                val raw = requireNotNull(data.readString())
                val saved = DisplayAudioRecord.decode(raw) != null && prefs.edit().putString(KEY, raw).commit()
                result.writeNoException()
                result.writeInt(if (saved) 1 else 0)
            }
        }
        return true
    }

    companion object {
        private const val KEY = "pending"
        private const val DESCRIPTOR = "com.agclio.display.audio.journal"
        private const val READ = IBinder.FIRST_CALL_TRANSACTION
        private const val WRITE = READ + 1
        private const val READ_UNLOCKED = READ + 2
        private fun <T> exchange(owner: IBinder, code: Int, send: Parcel.() -> Unit, receive: Parcel.() -> T): T? = runCatching {
            val request = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                request.writeInterfaceToken(DESCRIPTOR)
                request.send()
                check(owner.transact(code, request, reply, 0))
                reply.readException()
                reply.receive()
            } finally { request.recycle(); reply.recycle() }
        }.getOrNull()
        fun readUnlocked(owner: IBinder): Boolean? =
            exchange(owner, READ_UNLOCKED, {}) { when (readInt()) { 0 -> false; 1 -> true; else -> null } }
        fun load(owner: IBinder): List<DisplayAudioRecord>? =
            exchange(owner, READ, {}) { readString() }?.let(DisplayAudioRecord::decode)
        fun save(owner: IBinder, records: List<DisplayAudioRecord>): Boolean =
            exchange(owner, WRITE, { writeString(DisplayAudioRecord.encode(records)) }) { readInt() == 1 } == true
    }
}

/** A real, synchronous owner observation is required both before and after the query. */
internal fun verifyDisplayOwnerUnlocked(isAlive: () -> Boolean, readUnlocked: () -> Boolean?) {
    check(isAlive()) { "Independent display owner disconnected." }
    val unlocked = checkNotNull(readUnlocked()) { "Independent display owner screen state unconfirmed." }
    check(unlocked && isAlive()) { "Phone locked, screen off, or independent display owner disconnected." }
}
