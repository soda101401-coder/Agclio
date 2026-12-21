package ai.antigem.data.agent.acp

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

/** Ordered background writes. Chat snapshots and the append-only protocol trace have separate lifetimes. */
internal class AcpTranscriptStore(
    context: Context,
    scope: CoroutineScope,
    onLoad: (List<AcpChatBackend.Transcript>) -> Unit,
) {
    private val directory = File(context.filesDir, "acp-transcripts")
    private val legacy = context.getSharedPreferences("acp_transcripts", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val flushNow = Channel<Unit>(Channel.CONFLATED)
    private val snapshots = linkedMapOf<String, AcpChatBackend.Transcript?>()
    private val events = ArrayDeque<Pair<String, JsonObject>>()
    private val lock = Any()

    init {
        scope.launch(Dispatchers.IO) {
            val restored = load()
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { onLoad(restored) }
            try {
                for (ignored in wake) {
                    flushNow.tryReceive()
                    val (hasWork, immediate) = synchronized(lock) {
                        val work = snapshots.isNotEmpty() || events.isNotEmpty()
                        work to (snapshots.isNotEmpty() || events.size >= FLUSH_THRESHOLD)
                    }
                    if (!hasWork) continue
                    if (!immediate) {
                        withTimeoutOrNull(COALESCE_DELAY_MS) { flushNow.receive() }
                    }
                    flushPending()
                }
            } finally {
                flushPending()
            }
        }
    }

    private fun flushPending() {
        val (records, traceEvents) = synchronized(lock) {
            if (snapshots.isEmpty() && events.isEmpty()) return
            (snapshots.toMap() to events.toList()).also { snapshots.clear(); events.clear() }
        }
        for ((id, batch) in traceEvents.groupBy({ it.first }, { it.second })) {
            if (id in records && records[id] == null) continue
            guarded { appendBatch(id, batch) }
        }
        for ((id, record) in records) guarded {
            if (record != null) writeSnapshot(record) else {
                snapshot(id).delete()
                trace(id).delete()
                previousTrace(id).delete()
                legacy.edit().remove(id).commit()
            }
        }
    }

    fun save(record: AcpChatBackend.Transcript) {
        if (!record.hasHistory) return
        synchronized(lock) {
            val id = record.conversation.id
            if (snapshots[id] == record) return
            snapshots[id] = record
        }
        wake.trySend(Unit)
        flushNow.trySend(Unit)
    }

    fun append(id: String, event: JsonObject) {
        val shouldFlushNow = synchronized(lock) {
            if (events.size == MAX_BUFFERED_EVENTS) events.removeFirst()
            events.addLast(id to event)
            events.size >= FLUSH_THRESHOLD
        }
        wake.trySend(Unit)
        if (shouldFlushNow) flushNow.trySend(Unit)
    }

    fun delete(id: String) {
        synchronized(lock) {
            snapshots[id] = null
            events.removeAll { it.first == id }
        }
        wake.trySend(Unit)
        flushNow.trySend(Unit)
    }

    private fun appendBatch(id: String, batch: List<JsonObject>) {
        val file = trace(id)
        var size = file.length()
        var output: java.io.OutputStream? = null
        try {
            for (event in batch) {
                val line = (event.toString() + "\n").encodeToByteArray()
                if (line.size.toLong() > TRACE_LIMIT) continue
                if (size + line.size > TRACE_LIMIT) {
                    output?.close()
                    output = null
                    val previous = previousTrace(id)
                    previous.delete()
                    check(file.renameTo(previous)) { "Could not rotate ACP trace" }
                    size = 0
                }
                val stream = output ?: java.io.FileOutputStream(file, true).buffered().also { output = it }
                stream.write(line)
                size += line.size
            }
        } finally {
            output?.close()
        }
    }

    private fun trimOldTrace(file: File) {
        if (file.length() <= TRACE_LIMIT) return
        val tail = java.io.RandomAccessFile(file, "r").use { input ->
            input.seek(input.length() - TRACE_LIMIT)
            input.readLine() // The retained tail starts at a complete NDJSON record.
            ByteArray((input.length() - input.filePointer).toInt()).also(input::readFully)
        }
        file.writeBytes(tail)
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun load(): List<AcpChatBackend.Transcript> {
        directory.mkdirs()
        directory.listFiles().orEmpty().filter { it.name.endsWith(".ndjson") || it.name.endsWith(".ndjson.1") }
            .forEach { file -> guarded { trimOldTrace(file) } }
        for ((id, value) in legacy.all) guarded {
            val record = json.decodeFromString<AcpChatBackend.Transcript>(value as String)
            if (id != record.conversation.id || !validId(id)) return@guarded
            if (!snapshot(id).baseFile.exists()) {
                // Replace a partially migrated trace on retry, then commit the new snapshot.
                trace(id).delete()
                previousTrace(id).delete()
                appendBatch(id, record.updates)
                writeSnapshot(record.copy(updates = recentAcpUpdates(record.updates)))
            }
            legacy.edit().remove(id).commit()
        }
        return directory.listFiles().orEmpty().asSequence()
            .map { it.name.removeSuffix(".bak").removeSuffix(".new") }
            .filter { it.endsWith(".json") }
            .distinct()
            .map { it.removeSuffix(".json") }
            .filter(::validId)
            .mapNotNull { id ->
                runCatching {
                    snapshot(id).openRead().use { json.decodeFromStream<AcpChatBackend.Transcript>(it) }
                        .takeIf { it.conversation.id == id }
                }.onFailure { Log.w(TAG, "Could not read ACP snapshot $id", it) }.getOrNull()
            }.toList()
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun writeSnapshot(record: AcpChatBackend.Transcript) {
        val file = snapshot(record.conversation.id)
        val stream = file.startWrite()
        try {
            val output = stream.buffered()
            json.encodeToStream(record, output)
            output.flush()
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }

    private fun snapshot(id: String) = AtomicFile(File(directory, "$id.json"))
    private fun trace(id: String) = File(directory, "$id.ndjson")
    private fun previousTrace(id: String) = File(directory, "$id.ndjson.1")
    private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    private inline fun guarded(work: () -> Unit) {
        try {
            work()
        } catch (failure: Exception) {
            Log.w(TAG, "Could not persist ACP session", failure)
        }
    }

    private companion object {
        const val TAG = "AcpTranscriptStore"
        const val TRACE_LIMIT = 2L * 1024 * 1024
        const val COALESCE_DELAY_MS = 250L
        const val MAX_BUFFERED_EVENTS = 128
        const val FLUSH_THRESHOLD = 96
    }
}

internal fun recentAcpUpdates(updates: List<JsonObject>): List<JsonObject> =
    updates.asReversed().distinctBy { envelope ->
        val params = envelope["params"] as? JsonObject
        val update = params?.get("update") as? JsonObject
        update?.get("sessionUpdate") ?: envelope["method"]
    }.take(32).asReversed()
