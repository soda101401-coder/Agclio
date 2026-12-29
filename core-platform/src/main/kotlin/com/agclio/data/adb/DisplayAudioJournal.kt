package com.agclio.data.adb

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel

/** APP owns persistence. Only the existing authorized shell service can request its journal. */
internal class DisplayAudioJournal(context: Context) : Binder() {
    private val prefs = context.applicationContext.getSharedPreferences("display_audio_recovery", Context.MODE_PRIVATE)
    fun pending(): Boolean = prefs.getString(KEY, "").orEmpty().isNotEmpty()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != READ && code != WRITE) return super.onTransact(code, data, reply, flags)
        check(getCallingUid() == 2000)
        data.enforceInterface(DESCRIPTOR)
        val result = requireNotNull(reply)
        when (code) {
            READ -> { result.writeNoException(); result.writeString(prefs.getString(KEY, "")) }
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
        fun load(owner: IBinder): List<DisplayAudioRecord>? =
            exchange(owner, READ, {}) { readString() }?.let(DisplayAudioRecord::decode)
        fun save(owner: IBinder, records: List<DisplayAudioRecord>): Boolean =
            exchange(owner, WRITE, { writeString(DisplayAudioRecord.encode(records)) }) { readInt() == 1 } == true
    }
}
