package com.agclio.data.session

import android.database.sqlite.SQLiteDatabase
import com.agclio.data.local.AtomicFiles
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import com.agclio.domain.util.sha256Hex

/** Exact native send intent. Never a second session/transcript or an approval. */
@Serializable
enum class OutboxPhase { PENDING, DISPATCHING, UNKNOWN, REJECTED, ACCEPTED }

@Serializable
internal data class QueuedNativeTurn(
    val intentId: String,
    val key: SessionKey,
    val routeDigest: String,
    val runtimeId: String,
    val body: JsonObject,
    val resourceTxn: String? = null,
    val createdAtMs: Long,
    val displayText:String = "",
    val resourceKeys:List<String> = emptyList(),
    val attachmentCount:Int = 0,
    val phase: OutboxPhase = OutboxPhase.PENDING,
    val error: String? = null,
    val schemaVersion:Int=1,
    val awaitingEditorTransfer: Boolean = false,
) {
    // Receipt settlement must name a particular durable claim/row generation.
    // Never serialize this host-only CAS token into the frozen native command.
    @kotlinx.serialization.Transient
    internal var storageVersion: String? = null
}

/** UI-facing summary; never expose frozen hidden prompts, settings or base64. */
data class OfflineOutboxEntry(
    val intentId:String,val key:SessionKey,val createdAtMs:Long,val phase:OutboxPhase,
    val text:String,val attachmentCount:Int,val error:String?,
    val awaitingEditorTransfer:Boolean=false,
)
internal fun QueuedNativeTurn.summary() = OfflineOutboxEntry(intentId,key,createdAtMs,phase,
    displayText,attachmentCount,error,awaitingEditorTransfer)

internal fun outboxDigest(fields: List<String>): String =
    sha256Hex(fields.joinToString("") { "${it.length}:$it" })

/**
 * App-private transport journal. SQLite owns small routing/state rows and
 * chunked immutable command bodies; native receipt contracts are unchanged.
 */
internal class TurnOutbox(private val directory: File, private val maxTotalBytes:Long=32L*1024*1024) : AutoCloseable {
    companion object {
        private const val MAX_ROWS = 128
        private const val MAX_ROW_BYTES = 16 * 1024 * 1024
        private const val STATE_WRITE_RESERVE = 1024
        private const val CHUNK_BYTES = 256 * 1024 // CursorWindow cannot hold a 16MiB row.
        private const val DB_NAME = "outbox.sqlite3"
        private const val CUTOVER = "sqlite-ready"
        private val processLock = Any()
        private val instances = mutableMapOf<String, TurnOutbox>()
        fun open(directory: File): TurnOutbox = synchronized(processLock) {
            instances.getOrPut(directory.canonicalPath) {
                TurnOutbox(directory).also { store ->
                    try { store.recoverInterrupted() } catch (failure: Throwable) { store.close(); throw failure }
                }
            }
        }
        private fun params(flags: Int) = SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setErrorHandler { android.util.Log.e("AgclioOutbox", "Offline journal corrupt; preserved for recovery") }
        /** Do not create a DB, migrate or wake Rust just to discover work.
         * Unknown storage evidence must reach the controller's error path. */
        fun hasRows(directory: File): Boolean {
            val db = File(directory,DB_NAME)
            val marker = File(directory,CUTOVER)
            if (!marker.exists() && directory.list()?.any { it.endsWith(".json") } == true) return true
            if (!db.exists()) return marker.exists()
            return try {
                SQLiteDatabase.openDatabase(db,params(SQLiteDatabase.OPEN_READONLY).build()).use {
                    it.rawQuery("SELECT version,EXISTS(SELECT 1 FROM outbox_rows),EXISTS(SELECT 1 FROM outbox_chunks) FROM outbox_schema",null).use { cursor ->
                        !cursor.moveToFirst() || cursor.getInt(0)!=1 || cursor.getInt(1)!=0 || cursor.getInt(2)!=0 || cursor.moveToNext()
                    }
                }
            } catch (_: Exception) { true }
        }
    }

    private var handle: SQLiteDatabase? = null
    private val empty = JsonObject(emptyMap())
    private data class Meta(val row: QueuedNativeTurn, val bodyBytes: Int, val bodyHash: String, val metaBytes: Int)
    private fun validId(id: String) = id.length in 1..128 && id.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
    }
    private fun validateMeta(row: QueuedNativeTurn) {
        check(validId(row.intentId) && row.schemaVersion==1 && row.routeDigest.length==64 &&
            row.routeDigest.all { it in "0123456789abcdef" } &&
            row.runtimeId.isNotBlank() && row.key.profile.isNotBlank() && row.key.conversationId.isNotBlank()) {
            "Outbox owner is unconfirmed"
        }
    }
    private fun validate(row:QueuedNativeTurn) {
        validateMeta(row)
        if(row.phase==OutboxPhase.ACCEPTED)check(row.body.isEmpty())
        else check(row.body["command"]==JsonPrimitive("send")&&row.body["provider"]==JsonPrimitive(row.key.provider.wire)&&
            row.body["conversationId"]==JsonPrimitive(row.key.conversationId)&&row.body["clientTxnId"]==JsonPrimitive(row.intentId)){
            "Outbox send identity is invalid"
        }
    }
    private fun legacyFiles() = checkNotNull(directory.listFiles()).filter { it.name.endsWith(".json") }
    private fun readLegacy(file: File): QueuedNativeTurn {
        check(!Files.isSymbolicLink(file.toPath()) && file.length() in 1..MAX_ROW_BYTES.toLong())
        val row=SessionRuntimeJson.decodeFromString(QueuedNativeTurn.serializer(),file.readText())
        validate(row)
        check(file.name=="${row.intentId}.json") { "Invalid outbox storage" }
        return row
    }
    private inline fun <T> transaction(db: SQLiteDatabase, block: () -> T): T {
        db.beginTransactionNonExclusive()
        try { val value=block(); db.setTransactionSuccessful(); return value }
        finally { db.endTransaction() }
    }
    private fun database(): SQLiteDatabase {
        val path=File(directory,DB_NAME)
        val marker=File(directory,CUTOVER)
        handle?.let {
            check(path.isFile && marker.isFile) { "Offline journal missing after migration" }
            return it
        }
        check(!Files.isSymbolicLink(path.toPath()) && !Files.isSymbolicLink(marker.toPath()))
        check(!marker.exists() || (marker.isFile && marker.readText()=="1" && path.isFile)) {
            "Offline journal missing after migration"
        }
        val db=SQLiteDatabase.openDatabase(path,params(if(marker.exists()) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.CREATE_IF_NECESSARY)
            .setJournalMode("WAL").setSynchronousMode("FULL").build())
        try {
            val legacy=if(marker.exists()) emptyList() else legacyFiles()
            var imported=false
            transaction(db) {
                val tables=db.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('outbox_schema','outbox_rows','outbox_chunks')",null).use { c ->
                    check(c.moveToFirst()); c.getInt(0)
                }
                // Never recreate missing authoritative tables, even if the DB
                // still contains its schema version or a surviving cutover file.
                check(tables==3 || (tables==0 && !marker.exists())) { "Offline journal schema missing after migration" }
                db.execSQL("CREATE TABLE IF NOT EXISTS outbox_schema(version INTEGER PRIMARY KEY)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS outbox_rows(
                    id TEXT PRIMARY KEY,profile TEXT NOT NULL,provider TEXT NOT NULL,conversation TEXT NOT NULL,
                    route TEXT NOT NULL,created INTEGER NOT NULL,phase TEXT NOT NULL,generation TEXT NOT NULL,
                    meta_bytes INTEGER NOT NULL,body_bytes INTEGER NOT NULL,body_hash TEXT NOT NULL
                ) WITHOUT ROWID""")
                db.execSQL("CREATE INDEX IF NOT EXISTS outbox_scope ON outbox_rows(profile,provider,conversation,route,created,id)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS outbox_chunks(
                    id TEXT NOT NULL,part INTEGER NOT NULL,ordinal INTEGER NOT NULL,payload BLOB NOT NULL,
                    PRIMARY KEY(id,part,ordinal)
                ) WITHOUT ROWID""")
                val complete=db.rawQuery("SELECT version FROM outbox_schema",null).use { c ->
                    c.moveToFirst().also { if(it) check(c.getInt(0)==1 && !c.moveToNext()) }
                }
                if (!complete) {
                    check(!marker.exists()) { "Offline journal schema missing after migration" }
                    check(count(db)==0L && legacy.size<=MAX_ROWS) { "Incomplete outbox migration" }
                    for(file in legacy) {
                        val row=readLegacy(file)
                        // The previous process may already have dispatched this intent.
                        writeNew(db,if(row.phase==OutboxPhase.DISPATCHING)
                            row.copy(phase=OutboxPhase.UNKNOWN,error="Previous delivery was interrupted") else row,false)
                    }
                    db.execSQL("INSERT INTO outbox_schema VALUES(1)")
                    imported=true
                }
            }
            // A separate durable cutover receipt prevents a missing/corrupt DB from
            // falling back to obsolete commands. It is not a pending-state mirror.
            if(!marker.exists()) {
                AtomicFiles.writeBytesAtomic(marker,byteArrayOf(49),fsyncFile=true,fsyncDir=true,ownerOnly=true)
                // Only delete old rows after both committed DB and guard exist.
                if(imported) legacy.forEach { it.delete() }
            }
            handle=db
            return db
        } catch(failure: Throwable) { db.close(); throw failure }
    }
    private fun <T> locked(block: (SQLiteDatabase) -> T): T = synchronized(processLock) {
        check(directory.isDirectory || directory.mkdirs()) { "Outbox storage unavailable" }
        // Keep the existing cross-process boundary, including legacy import.
        RandomAccessFile(File(directory,"lock"),"rw").use { lock ->
            lock.channel.lock().use { val db=database(); transaction(db) { block(db) } }
        }
    }
    override fun close() = synchronized(processLock) { handle?.close(); handle=null }
    private fun count(db:SQLiteDatabase):Long = db.rawQuery("SELECT count(*) FROM outbox_rows",null).use { c ->
        check(c.moveToFirst()); c.getLong(0)
    }
    private fun encodeMeta(row:QueuedNativeTurn)=SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(),row.copy(body=empty)).toByteArray(Charsets.UTF_8)
    private fun writeChunks(db:SQLiteDatabase,id:String,part:Int,bytes:ByteArray) {
        for(start in bytes.indices step CHUNK_BYTES) db.execSQL("INSERT INTO outbox_chunks VALUES(?,?,?,?)",
            arrayOf<Any>(id,part,start/CHUNK_BYTES,bytes.copyOfRange(start,minOf(bytes.size,start+CHUNK_BYTES))))
    }
    private fun chunks(db:SQLiteDatabase,id:String,part:Int,size:Int):ByteArray {
        check(size in 1..MAX_ROW_BYTES)
        val out=ByteArrayOutputStream(size)
        db.rawQuery("SELECT ordinal,payload FROM outbox_chunks WHERE id=? AND part=? ORDER BY ordinal",arrayOf(id,part.toString())).use { c ->
            var ordinal=0
            while(c.moveToNext()) {
                check(c.getInt(0)==ordinal++)
                val bytes=c.getBlob(1)
                check(bytes.size==minOf(CHUNK_BYTES,size-out.size()) && bytes.isNotEmpty()) { "Incomplete outbox body" }
                out.write(bytes)
            }
        }
        check(out.size()==size) { "Incomplete outbox body" }
        return out.toByteArray()
    }
    private fun meta(db:SQLiteDatabase,id:String):Meta? {
        require(validId(id)) { "Invalid outbox intent" }
        return db.rawQuery(
            "SELECT profile,provider,conversation,route,created,phase,generation,meta_bytes,body_bytes,body_hash FROM outbox_rows WHERE id=?",
            arrayOf(id)).use { c ->
            if(!c.moveToFirst()) return@use null
            val metaBytes=c.getInt(7)
            val bodyBytes=c.getInt(8)
            val row=SessionRuntimeJson.decodeFromString(QueuedNativeTurn.serializer(),chunks(db,id,0,metaBytes).toString(Charsets.UTF_8))
            validateMeta(row)
            check(row.intentId==id && row.body.isEmpty() && row.key.profile==c.getString(0) &&
                row.key.provider.wire==c.getString(1) && row.key.conversationId==c.getString(2) &&
                row.routeDigest==c.getString(3) && row.createdAtMs==c.getLong(4) && row.phase.name==c.getString(5) &&
                (row.phase==OutboxPhase.ACCEPTED)==(bodyBytes==0)) { "Invalid outbox metadata" }
            row.storageVersion=c.getString(6)
            check(bodyBytes in 0..MAX_ROW_BYTES && metaBytes.toLong()+maxOf(0,bodyBytes-2)<=MAX_ROW_BYTES)
            Meta(row,bodyBytes,c.getString(9),metaBytes)
        }
    }
    private fun full(db:SQLiteDatabase,meta:Meta):QueuedNativeTurn {
        if(meta.bodyBytes==0) return meta.row
        val bytes=chunks(db,meta.row.intentId,1,meta.bodyBytes)
        check(sha256Hex(bytes)==meta.bodyHash) { "Frozen outbox body changed" }
        return meta.row.copy(body=SessionRuntimeJson.decodeFromString(JsonObject.serializer(),bytes.toString(Charsets.UTF_8)))
            .also { validate(it); it.storageVersion=meta.row.storageVersion }
    }
    private fun writeNew(db:SQLiteDatabase,row:QueuedNativeTurn,enforceCapacity:Boolean):QueuedNativeTurn {
        validate(row)
        val metadata=encodeMeta(row)
        val body=if(row.phase==OutboxPhase.ACCEPTED) ByteArray(0) else
            SessionRuntimeJson.encodeToString(JsonObject.serializer(),row.body).toByteArray(Charsets.UTF_8)
        val size=metadata.size.toLong()+maxOf(0,body.size-2)
        check(size<=MAX_ROW_BYTES-(if(enforceCapacity) STATE_WRITE_RESERVE else 0)) { "Offline message is too large" }
        if(enforceCapacity) {
            val count=count(db); check(count<MAX_ROWS) { "Offline message queue is full" }
            val total=db.rawQuery("SELECT coalesce(sum(meta_bytes+max(0,body_bytes-2)),0) FROM outbox_rows",null).use { c ->
                check(c.moveToFirst()); c.getLong(0)
            }
            check(total<=maxTotalBytes-size-(count+1)*STATE_WRITE_RESERVE) { "Offline queue storage limit reached" }
        }
        val version=UUID.randomUUID().toString()
        db.execSQL("INSERT INTO outbox_rows VALUES(?,?,?,?,?,?,?,?,?,?,?)",arrayOf<Any>(
            row.intentId,row.key.profile,row.key.provider.wire,row.key.conversationId,row.routeDigest,row.createdAtMs,
            row.phase.name,version,metadata.size,body.size,sha256Hex(body)))
        writeChunks(db,row.intentId,0,metadata)
        writeChunks(db,row.intentId,1,body)
        return row.copy().also { it.storageVersion=version }
    }
    private fun update(db:SQLiteDatabase,prior:Meta,next:QueuedNativeTurn):QueuedNativeTurn {
        val metadata=encodeMeta(next)
        val dropBody=next.phase==OutboxPhase.ACCEPTED
        val bodyBytes=if(dropBody) 0 else prior.bodyBytes
        val size=metadata.size.toLong()+maxOf(0,bodyBytes-2)
        check(size<=MAX_ROW_BYTES) { "Offline message is too large" }
        val total=db.rawQuery("SELECT coalesce(sum(meta_bytes+max(0,body_bytes-2)),0) FROM outbox_rows WHERE id<>?",arrayOf(next.intentId)).use { c ->
            check(c.moveToFirst()); c.getLong(0)
        }
        check(total<=maxTotalBytes-size) { "Offline queue storage limit reached" }
        val version=UUID.randomUUID().toString()
        db.execSQL("UPDATE outbox_rows SET phase=?,generation=?,meta_bytes=?,body_bytes=?,body_hash=? WHERE id=? AND generation=?",
            arrayOf<Any>(next.phase.name,version,metadata.size,bodyBytes,if(dropBody) sha256Hex(ByteArray(0)) else prior.bodyHash,
                next.intentId,checkNotNull(prior.row.storageVersion)))
        checkOneChange(db)
        db.execSQL("DELETE FROM outbox_chunks WHERE id=? AND part=0",arrayOf(next.intentId))
        writeChunks(db,next.intentId,0,metadata)
        if(dropBody) db.execSQL("DELETE FROM outbox_chunks WHERE id=? AND part=1",arrayOf(next.intentId))
        return next.also { it.storageVersion=version }
    }
    private fun checkOneChange(db:SQLiteDatabase) {
        db.rawQuery("SELECT changes()",null).use { c -> check(c.moveToFirst() && c.getInt(0)==1) { "Outbox generation changed" } }
    }
    private fun sameScope(row:QueuedNativeTurn,key:SessionKey,route:String)=row.key==key && row.routeDigest==route
    private fun scopedIds(db:SQLiteDatabase,key:SessionKey,route:String,next:Boolean=false):List<String> =
        db.rawQuery("SELECT id FROM outbox_rows WHERE profile=? AND provider=? AND conversation=? AND route=?"+
            (if(next) " AND phase<>'ACCEPTED'" else "")+" ORDER BY created,id"+(if(next) " LIMIT 1" else ""),
            arrayOf(key.profile,key.provider.wire,key.conversationId,route)).use { c ->
            buildList { while(c.moveToNext()) add(c.getString(0)) }
        }
    fun recoverInterrupted() = locked { db ->
        val ids=db.rawQuery("SELECT id FROM outbox_rows WHERE phase='DISPATCHING'",null).use { c ->
            buildList { while(c.moveToNext()) add(c.getString(0)) }
        }
        ids.forEach { id ->
            val prior=checkNotNull(meta(db,id))
            update(db,prior,prior.row.copy(phase=OutboxPhase.UNKNOWN,error="Previous delivery was interrupted"))
        }
    }
    fun insert(row:QueuedNativeTurn):QueuedNativeTurn=locked { db ->
        require(row.phase==OutboxPhase.PENDING && row.routeDigest.length==64 && row.runtimeId.isNotBlank())
        val previous=meta(db,row.intentId)?.let { full(db,it) }
        if(previous!=null) {
            check(previous.copy(phase=row.phase,error=row.error,createdAtMs=row.createdAtMs,awaitingEditorTransfer=row.awaitingEditorTransfer)==row) {
                "Outbox intent conflicts with existing submission"
            }
            previous
        } else writeNew(db,row,true)
    }
    fun list(key:SessionKey,route:String):List<OfflineOutboxEntry> = locked { db ->
        scopedIds(db,key,route).map { checkNotNull(meta(db,it)).row.summary() }
    }
    fun find(id:String,key:SessionKey,route:String):QueuedNativeTurn?=locked { db ->
        meta(db,id)?.takeIf { sameScope(it.row,key,route) }?.let { full(db,it) }
    }
    /** FIFO selection carries only metadata. Claim loads a PENDING body once;
     * UNKNOWN receipt resolution explicitly loads its exact frozen body. */
    fun next(key:SessionKey,route:String):OfflineOutboxEntry?=locked { db ->
        scopedIds(db,key,route,true).singleOrNull()?.let { checkNotNull(meta(db,it)).row.summary() }
    }
    fun acknowledgeEditorTransfer(id:String,key:SessionKey,route:String):Boolean=locked { db ->
        val prior=meta(db,id) ?: return@locked false
        val row=prior.row
        if(!sameScope(row,key,route)) return@locked false
        if(row.awaitingEditorTransfer) {
            check(row.phase==OutboxPhase.PENDING)
            update(db,prior,row.copy(awaitingEditorTransfer=false))
        }
        true
    }
    fun claim(id:String,key:SessionKey,route:String):QueuedNativeTurn?=locked { db ->
        val prior=meta(db,id) ?: return@locked null
        val row=prior.row
        if(!sameScope(row,key,route) || row.phase!=OutboxPhase.PENDING || row.awaitingEditorTransfer) return@locked null
        update(db,prior,full(db,prior).copy(phase=OutboxPhase.DISPATCHING,error=null))
    }
    fun transition(row:QueuedNativeTurn,phase:OutboxPhase,error:String?=null):QueuedNativeTurn?=locked { db ->
        val prior=meta(db,row.intentId) ?: return@locked null
        if(prior.row.storageVersion!=row.storageVersion || prior.row!=row.copy(body=empty)) return@locked null
        val allowed=when(row.phase) {
            OutboxPhase.PENDING -> false
            OutboxPhase.DISPATCHING -> phase in setOf(OutboxPhase.PENDING,OutboxPhase.REJECTED,OutboxPhase.UNKNOWN,OutboxPhase.ACCEPTED)
            OutboxPhase.UNKNOWN -> phase==OutboxPhase.ACCEPTED
            OutboxPhase.REJECTED -> phase==OutboxPhase.PENDING
            OutboxPhase.ACCEPTED -> false
        }
        if(!allowed) return@locked null
        update(db,prior,row.copy(phase=phase,error=error?.take(256),body=if(phase==OutboxPhase.ACCEPTED) empty else row.body))
    }
    fun remove(row:QueuedNativeTurn):Boolean=locked { db ->
        val prior=meta(db,row.intentId) ?: return@locked false
        if(prior.row.storageVersion!=row.storageVersion || prior.row!=row.copy(body=empty) ||
            row.phase !in setOf(OutboxPhase.PENDING,OutboxPhase.REJECTED,OutboxPhase.ACCEPTED)) return@locked false
        db.execSQL("DELETE FROM outbox_chunks WHERE id=?",arrayOf(row.intentId))
        db.execSQL("DELETE FROM outbox_rows WHERE id=? AND generation=?",arrayOf(row.intentId,checkNotNull(row.storageVersion)))
        checkOneChange(db)
        true
    }
}
