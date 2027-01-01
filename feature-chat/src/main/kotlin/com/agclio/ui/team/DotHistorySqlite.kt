package com.agclio.ui.team

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/**
 * Host-only offline journal. One process writer, Rust may read committed
 * message rows for attachment protection. The canonical Rust history and its
 * writer receipts live elsewhere; do not wake Rust from this storage.
 */
internal class DotHistorySqlite(private val directory: File) : AutoCloseable {
    private val path = File(directory, "offline.sqlite3")
    private var handle: SQLiteDatabase? = null

    private fun database(create: Boolean): SQLiteDatabase? {
        handle?.let { return it }
        if (!create && !path.exists()) return null
        if (create) directory.mkdirs()
        val params = SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setJournalMode("WAL")
            .setSynchronousMode("FULL")
            // The Android default corruption handler can delete the database.
            // Never discard an offline outbox merely because it failed to read.
            .setErrorHandler { android.util.Log.e("AgclioDotHistory", "Offline journal database corrupt; preserved for recovery") }
            .build()
        val db = SQLiteDatabase.openDatabase(path, params)
        try {
            transaction(db) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS dot_offline_documents(
                        scope TEXT PRIMARY KEY, writer TEXT NOT NULL, next_seq INTEGER NOT NULL,
                        scalar_json TEXT, deleted INTEGER NOT NULL DEFAULT 0
                    ) WITHOUT ROWID
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS dot_offline_messages(
                        scope TEXT NOT NULL, position INTEGER NOT NULL, payload TEXT NOT NULL,
                        PRIMARY KEY(scope, position)
                    ) WITHOUT ROWID
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS dot_offline_outbox(
                        scope TEXT NOT NULL, seq INTEGER NOT NULL, payload TEXT NOT NULL,
                        PRIMARY KEY(scope, seq)
                    ) WITHOUT ROWID
                """.trimIndent())
            }
        } catch (failure: Exception) {
            db.close()
            throw failure
        }
        handle = db
        return db
    }

    fun scope(file: File): String =
        if (file.name == "threads_index.json" && file.parentFile == directory) "index"
        else "room:${file.nameWithoutExtension}"

    /** null = no migration marker for this document; never fall back on database errors. */
    fun read(file: File): DotHistoryEntry? {
        val db = database(false) ?: return null
        val scope = scope(file)
        return db.rawQuery(
            "SELECT writer,next_seq,scalar_json,deleted FROM dot_offline_documents WHERE scope=?",
            arrayOf(scope),
        ).use { meta ->
            if (!meta.moveToFirst()) return@use null
            val writer = meta.getString(0)
            val next = meta.getLong(1)
            val deleted = meta.getInt(3) != 0
            val value = if (deleted) JSONArray() else if (!meta.isNull(2)) {
                JSONTokener(meta.getString(2)).nextValue()
            } else JSONArray().apply {
                db.rawQuery(
                    "SELECT payload FROM dot_offline_messages WHERE scope=? ORDER BY position",
                    arrayOf(scope),
                ).use { cursor ->
                    while (cursor.moveToNext()) put(JSONTokener(cursor.getString(0)).nextValue())
                }
            }
            val pending = JSONArray()
            db.rawQuery(
                "SELECT payload FROM dot_offline_outbox WHERE scope=? ORDER BY seq",
                arrayOf(scope),
            ).use { cursor ->
                while (cursor.moveToNext()) pending.put(JSONObject(cursor.getString(0)))
            }
            DotHistoryEntry(writer, next, value, pending, deleted = deleted)
        }
    }

    fun write(file: File, entry: DotHistoryEntry) {
        val db = checkNotNull(database(true))
        transaction(db) { writeEntry(db, scope(file), entry) }
    }

    fun writeDeletion(indexFile: File, index: DotHistoryEntry, roomFile: File, room: DotHistoryEntry) {
        val db = checkNotNull(database(true))
        transaction(db) {
            writeEntry(db, scope(indexFile), index)
            writeEntry(db, scope(roomFile), room)
        }
    }

    private fun writeEntry(db: SQLiteDatabase, scope: String, entry: DotHistoryEntry) {
        val rows = entry.value as? JSONArray
        val scalar = if (rows == null) entry.value.toString() else null
        db.execSQL(
            """INSERT INTO dot_offline_documents(scope,writer,next_seq,scalar_json,deleted)
                VALUES(?,?,?,?,?) ON CONFLICT(scope) DO UPDATE SET
                writer=excluded.writer,next_seq=excluded.next_seq,scalar_json=excluded.scalar_json,deleted=excluded.deleted
                WHERE writer<>excluded.writer OR next_seq<>excluded.next_seq
                    OR scalar_json IS NOT excluded.scalar_json OR deleted<>excluded.deleted""".trimIndent(),
            arrayOf<Any?>(scope, entry.writer, entry.next, scalar, if (entry.deleted) 1 else 0),
        )
        db.execSQL("DELETE FROM dot_offline_messages WHERE scope=? AND position>=?",
            arrayOf<Any?>(scope, rows?.length() ?: 0))
        for (position in 0 until (rows?.length() ?: 0)) {
            db.execSQL(
                """INSERT INTO dot_offline_messages(scope,position,payload) VALUES(?,?,?)
                    ON CONFLICT(scope,position) DO UPDATE SET payload=excluded.payload
                    WHERE payload<>excluded.payload""".trimIndent(),
                arrayOf<Any?>(scope, position, JSONArray().put(rows!!.get(position)).toString().let { it.substring(1, it.length - 1) }),
            )
        }
        // Acknowledged rows are physically removed by sequence without dropping newer pending intents.
        val retained = (0 until entry.changes.length()).associate { i ->
            val change = entry.changes.getJSONObject(i)
            change.getLong("seq") to change.toString()
        }
        check(retained.size == entry.changes.length()) { "Duplicate Dot history writer sequence" }
        val obsolete = mutableListOf<Long>()
        db.rawQuery("SELECT seq FROM dot_offline_outbox WHERE scope=?", arrayOf(scope)).use { cursor ->
            while (cursor.moveToNext()) if (cursor.getLong(0) !in retained) obsolete += cursor.getLong(0)
        }
        for (seq in obsolete) db.execSQL("DELETE FROM dot_offline_outbox WHERE scope=? AND seq=?", arrayOf<Any?>(scope, seq))
        for ((seq, payload) in retained) {
            db.execSQL(
                """INSERT INTO dot_offline_outbox(scope,seq,payload) VALUES(?,?,?)
                    ON CONFLICT(scope,seq) DO UPDATE SET payload=excluded.payload
                    WHERE payload<>excluded.payload""".trimIndent(),
                arrayOf<Any?>(scope, seq, payload),
            )
        }
    }

    private inline fun <T> transaction(db: SQLiteDatabase, action: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            val result = action()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        handle?.close()
        handle = null
    }
}

internal data class DotHistoryEntry(
    val writer: String,
    val next: Long,
    val value: Any,
    val changes: JSONArray,
    val persisted: Boolean = true,
    val deleted: Boolean = false,
)
