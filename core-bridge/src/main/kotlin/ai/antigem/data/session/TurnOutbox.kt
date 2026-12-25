package ai.antigem.data.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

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
)

/** UI-facing summary; never expose frozen hidden prompts, settings or base64. */
data class OfflineOutboxEntry(
    val intentId:String,val key:SessionKey,val createdAtMs:Long,val phase:OutboxPhase,
    val text:String,val attachmentCount:Int,val error:String?,
    val awaitingEditorTransfer:Boolean=false,
)
internal fun QueuedNativeTurn.summary() = OfflineOutboxEntry(intentId,key,createdAtMs,phase,
    displayText,attachmentCount,error,awaitingEditorTransfer)

internal fun outboxDigest(fields: List<String>): String = MessageDigest.getInstance("SHA-256")
    .digest(fields.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

/**
 * File-backed, bounded application-private transport journal. One row per user
 * intent and one atomic admission transition. Unknown is never retryable.
 */
internal class TurnOutbox(private val directory: File, private val maxTotalBytes:Long=32L*1024*1024) {
    companion object {
        private const val MAX_ROWS = 128
        private const val MAX_ROW_BYTES = 16 * 1024 * 1024
        private const val STATE_WRITE_RESERVE = 1024
        private val processLock = Any()
        private val instances = mutableMapOf<String, TurnOutbox>()
        fun open(directory: File): TurnOutbox = synchronized(processLock) {
            instances.getOrPut(directory.canonicalPath) {
                TurnOutbox(directory).also { it.recoverInterrupted() }
            }
        }
    }

    private fun validId(id: String) = id.length in 1..128 && id.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
    }
    private fun file(id: String): File {
        require(validId(id)) { "Invalid outbox intent" }
        return File(directory, "$id.json")
    }
    private fun <T> locked(block: () -> T): T = synchronized(processLock) {
        check(directory.isDirectory || directory.mkdirs()) { "Outbox storage unavailable" }
        RandomAccessFile(File(directory, "lock"), "rw").use { lock ->
            lock.channel.lock().use { block() }
        }
    }
    private fun validate(row:QueuedNativeTurn) {
        check(row.schemaVersion==1 && row.routeDigest.length==64 && row.routeDigest.all{it in "0123456789abcdef"} &&
            row.runtimeId.isNotBlank() && row.key.profile.isNotBlank() && row.key.conversationId.isNotBlank()){"Outbox owner is unconfirmed"}
        if(row.phase==OutboxPhase.ACCEPTED)check(row.body.isEmpty())
        else check(row.body["command"]==JsonPrimitive("send")&&row.body["provider"]==JsonPrimitive(row.key.provider.wire)&&
            row.body["conversationId"]==JsonPrimitive(row.key.conversationId)&&row.body["clientTxnId"]==JsonPrimitive(row.intentId)){
            "Outbox send identity is invalid"
        }
    }
    private fun read(f: File): QueuedNativeTurn {
        check(!Files.isSymbolicLink(f.toPath()) && f.length() in 1..MAX_ROW_BYTES.toLong())
        val row = SessionRuntimeJson.decodeFromString(QueuedNativeTurn.serializer(), f.readText())
        check(file(row.intentId).name == f.name) { "Invalid outbox storage" }
        validate(row);return row
    }
    private fun files(): List<File> = checkNotNull(directory.listFiles()).filter{it.name.endsWith(".json")}
    private fun write(row: QueuedNativeTurn, inserting:Boolean=false) {
        validate(row)
        val bytes = SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(), row).toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_ROW_BYTES - if(inserting) STATE_WRITE_RESERVE else 0) { "Offline message is too large" }
        val dst = file(row.intentId)
        val all=files()
        val used=all.sumOf { it.length() }-if(dst.exists())dst.length()else 0L
        val reserve=if(inserting) (all.size+1L)*STATE_WRITE_RESERVE else 0L
        check(used <= maxTotalBytes - bytes.size - reserve){"Offline queue storage limit reached"}
        val temp = File(directory, ".${row.intentId}-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use {
                check(temp.setReadable(false, false) && temp.setWritable(false, false) &&
                    temp.setReadable(true, true) && temp.setWritable(true, true))
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temp.toPath(),dst.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            syncDirectory()
        } finally { temp.delete() }
    }
    private fun syncDirectory() { FileChannel.open(directory.toPath(),StandardOpenOption.READ).use { it.force(true) } }
    private fun sameScope(row: QueuedNativeTurn, key: SessionKey, route: String) =
        row.key == key && row.routeDigest == route

    fun recoverInterrupted() = locked {
        // A process may die after writing but before atomic rename. The same
        // cross-process lock proves these private temp files are no longer live.
        checkNotNull(directory.listFiles()).filter { it.name.startsWith(".") && it.name.endsWith(".tmp") }.forEach{it.delete()}
        files().forEach { f ->
            val row=read(f)
            if(row.phase==OutboxPhase.DISPATCHING)write(row.copy(phase=OutboxPhase.UNKNOWN,error="Previous delivery was interrupted"))
        }
    }
    fun insert(row: QueuedNativeTurn): QueuedNativeTurn = locked {
        require(row.phase == OutboxPhase.PENDING && row.routeDigest.length == 64 && row.runtimeId.isNotBlank())
        val f = file(row.intentId)
        if (f.exists()) {
            val previous = read(f)
            check(previous.copy(phase = row.phase, error = row.error, createdAtMs = row.createdAtMs, awaitingEditorTransfer = row.awaitingEditorTransfer) == row) { "Outbox intent conflicts with existing submission" }
            return@locked previous
        }
        check(files().size < MAX_ROWS) { "Offline message queue is full" }
        write(row,inserting=true); row
    }
    // Never retain the entire queue's JSON/base64 payloads in memory to list
    // it. Read one row, emit only the small summary, and drop its body.
    fun list(key:SessionKey,route:String):List<OfflineOutboxEntry> = locked {
        files().asSequence().map(::read).filter { sameScope(it,key,route) }.map{it.summary()}
            .sortedWith(compareBy({it.createdAtMs},{it.intentId})).toList()
    }
    fun find(id:String,key:SessionKey,route:String):QueuedNativeTurn? = locked {
        file(id).takeIf(File::exists)?.let(::read)?.takeIf{sameScope(it,key,route)}
    }
    fun next(key:SessionKey,route:String):QueuedNativeTurn? = locked {
        files().asSequence().map(::read).filter{sameScope(it,key,route)&&it.phase!=OutboxPhase.ACCEPTED}
            .minWithOrNull(compareBy({it.createdAtMs},{it.intentId}))
    }
    /** The editor recovery record is released before network delivery is allowed.
     * A process death between journal insertion and UI callback leaves a visible
     * recoverable local row, never an automatically dispatched duplicate. */
    fun acknowledgeEditorTransfer(id:String,key:SessionKey,route:String):Boolean = locked {
        val row=file(id).takeIf(File::exists)?.let(::read) ?: return@locked false
        if(!sameScope(row,key,route)) return@locked false
        if(row.awaitingEditorTransfer) {
            check(row.phase==OutboxPhase.PENDING)
            write(row.copy(awaitingEditorTransfer=false))
        }
        true
    }
    fun claim(id: String, key: SessionKey, route: String): QueuedNativeTurn? = locked {
        val row = file(id).takeIf(File::exists)?.let(::read) ?: return@locked null
        if (!sameScope(row,key,route) || row.phase != OutboxPhase.PENDING || row.awaitingEditorTransfer) return@locked null
        val next = row.copy(phase = OutboxPhase.DISPATCHING, error = null); write(next); next
    }
    fun transition(row: QueuedNativeTurn, phase: OutboxPhase, error: String? = null): QueuedNativeTurn? = locked {
        val prior = file(row.intentId).takeIf(File::exists)?.let(::read) ?: return@locked null
        if (prior != row) return@locked null
        val allowed = when (prior.phase) {
            OutboxPhase.PENDING -> false
            OutboxPhase.DISPATCHING -> phase in setOf(OutboxPhase.PENDING, OutboxPhase.REJECTED, OutboxPhase.UNKNOWN, OutboxPhase.ACCEPTED)
            OutboxPhase.UNKNOWN -> phase == OutboxPhase.ACCEPTED
            OutboxPhase.REJECTED -> phase == OutboxPhase.PENDING
            OutboxPhase.ACCEPTED -> false
        }
        if (!allowed) return@locked null
        val next = prior.copy(phase = phase,error = error?.take(256),
            body=if(phase==OutboxPhase.ACCEPTED) JsonObject(emptyMap()) else prior.body)
        write(next); next
    }
    fun remove(row: QueuedNativeTurn): Boolean = locked {
        val f = file(row.intentId)
        if (!f.exists() || read(f) != row || row.phase !in setOf(OutboxPhase.PENDING, OutboxPhase.REJECTED, OutboxPhase.ACCEPTED)) return@locked false
        check(f.delete()) { "Cannot remove outbox entry" }; syncDirectory(); true
    }
}
