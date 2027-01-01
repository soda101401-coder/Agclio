package com.agclio.ui.team

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** App-owned disk projection and reliable outbox. Rust decides/commits the history operations. */
internal class DotHistoryJournal(directory: File) : AutoCloseable {
    private val storage = DotHistorySqlite(directory)
    data class Batch(val writer: String, val changes: JSONArray)
    data class Acknowledgement(val value: Any, val more: Boolean)
    @Synchronized
    fun cached(file: File): Any? = runCatching { read(file, file.name == "threads_index.json").value }
        .onFailure { android.util.Log.e("AgclioDotHistory", "Unreadable history projection", it) }.getOrNull()

    @Synchronized
    fun capture(file: File, index: Boolean): Batch {
        val entry = read(file, index)
        if (!entry.persisted) write(file, entry)
        val batch = JSONArray()
        var bytes = 0
        for (change in entry.changes.objects()) {
            val size = change.toString().toByteArray(Charsets.UTF_8).size
            if (batch.length() > 0 && bytes + size > 512 * 1024) break
            batch.put(change)
            bytes += size
        }
        return Batch(entry.writer, batch)
    }

    @Synchronized
    fun stage(file: File, index: Boolean, changes: List<JSONObject>) {
        if (changes.isEmpty()) return
        val entry = read(file, index)
        if (entry.deleted) return
        var next = entry.next
        var value = entry.value
        val pending = JSONArray(entry.changes.toString())
        for (intent in changes) {
            val change = JSONObject(intent.toString()).put("seq", next++)
            pending.put(change)
            value = projectDotHistoryChange(value, change)
        }
        write(file, DotHistoryEntry(entry.writer, next, value, pending))
    }

    @Synchronized
    fun acknowledge(file: File, writer: String, accepted: Long, canonical: Any): Acknowledgement? {
        val entry = read(file, file.name == "threads_index.json")
        if (entry.writer != writer || accepted < 0) return null
        if (entry.deleted) return Acknowledgement(JSONArray(), false)
        val remaining = JSONArray()
        var value = canonical
        for (change in entry.changes.objects()) {
            if (change.getLong("seq") > accepted) {
                remaining.put(change)
                value = projectDotHistoryChange(value, change)
            }
        }
        write(file, DotHistoryEntry(writer, maxOf(entry.next, accepted + 1), value, remaining))
        return Acknowledgement(value, remaining.length() > 0)
    }

    @Synchronized
    fun acceptRoomDeletion(file: File, canonical: JSONObject, roomFile: File) {
        val entry = read(file, true)
        var value: Any = canonical
        for (change in entry.changes.objects()) value = projectDotHistoryChange(value, change)
        val room = storage.read(roomFile) ?: DotHistoryEntry(UUID.randomUUID().toString(), 1, JSONArray(), JSONArray())
        storage.writeDeletion(file, entry.copy(value = value), roomFile,
            room.copy(value = JSONArray(), changes = JSONArray(), deleted = true))
        // Legacy files are migration backups until this explicit user deletion.
        AtomicFile(roomFile).delete()
    }

    @Synchronized
    override fun close() = storage.close()

    private fun readRaw(file: File): Any? = try {
        JSONTokener(AtomicFile(file).readFully().toString(Charsets.UTF_8)).nextValue()
    } catch (_: FileNotFoundException) { null }

    private fun read(file: File, index: Boolean): DotHistoryEntry {
        storage.read(file)?.let { return it }
        val raw = readRaw(file)
        val objectRaw = raw as? JSONObject
        if (objectRaw?.optBoolean("dotJournal", false) == true) {
            return DotHistoryEntry(objectRaw.getString("writer"), objectRaw.getLong("next"),
                objectRaw.get("value"), objectRaw.getJSONArray("changes"), persisted = false)
        }
        val value = raw ?: if (index) JSONObject.NULL else JSONArray()
        check(value == JSONObject.NULL || if (index) value is JSONObject else value is JSONArray) {
            "Unreadable Dot history cache"
        }
        // Old fallback files have no receipt. Import unique records without replacing native rows.
        val changes = JSONArray()
        if (raw != null) changes.put(JSONObject().put("seq", 1).put("kind", "import").put("value", value))
        return DotHistoryEntry(UUID.randomUUID().toString(), if (raw == null) 1 else 2, value, changes, persisted = false)
    }

    private fun write(file: File, entry: DotHistoryEntry) = storage.write(file, entry)
}

/** Replays pending UI intent only over the last confirmed projection; never dispatches a CLI. */
internal fun projectDotHistoryChange(value: Any, change: JSONObject): Any {
    val kind = change.getString("kind")
    if (kind == "index" || (kind == "import" && change.get("value") is JSONObject)) {
        val incoming = change.getJSONObject("value")
        val prior = change.optJSONObject("previous")
        val result = (value as? JSONObject)?.let { JSONObject(it.toString()) } ?: return incoming
        if (prior != null && prior.optString("activeThreadId") != incoming.optString("activeThreadId")) {
            result.put("activeThreadId", incoming.optString("activeThreadId"))
        }
        result.put("hiddenBackendConversationIds", combinedIds(result.optJSONArray("hiddenBackendConversationIds"), incoming.optJSONArray("hiddenBackendConversationIds")))
        val rows = result.optJSONArray("threads").objects().toMutableList()
        val deleted = result.optJSONArray("deletedRoomIds")
        for (item in incoming.optJSONArray("threads").objects()) {
            val id = item.optString("id")
            if ((0 until (deleted?.length() ?: 0)).any { deleted?.optString(it) == id }) continue
            val current = rows.firstOrNull { it.optString("id") == id }
            if (current == null) { rows.add(item); continue }
            val old = prior?.optJSONArray("threads").objects().firstOrNull { it.optString("id") == id }
            for (key in item.keys()) {
                if (key == "boundBackendConversationIds" || key == "boundTeamRootIds") {
                    current.put(key, combinedIds(current.optJSONArray(key), item.optJSONArray(key)))
                } else if (!current.has(key) || prior != null && old?.opt(key)?.toString() != item.opt(key)?.toString()) {
                    current.put(key, item.get(key))
                }
            }
        }
        if ((0 until (deleted?.length() ?: 0)).any { deleted?.optString(it) == result.optString("activeThreadId") }) {
            result.put("activeThreadId", TeamDotConversationStore.SOLO_STREAM_ID)
        }
        return result.put("threads", JSONArray(rows))
    }
    val rows = (value as? JSONArray).objects().toMutableList()
    when (kind) {
        "import" -> {
            for (item in change.optJSONArray("value").objects()) {
                if (rows.none { it.optString("id") == item.optString("id") }) rows += item
            }
            rows.sortBy { it.optLong("ts") }
        }
        "upsert", "enqueue_group" -> {
            if (kind == "enqueue_group" && !change.optBoolean("visible")) return value
            val item = JSONObject(change.getJSONObject("item").toString())
            val at = rows.indexOfFirst { it.optString("id") == item.optString("id") }
            if (at < 0) rows += item else {
                // A later native/UI message upsert cannot roll back the local reaction.
                val prior = rows[at]
                if (prior.has("reactions")) item.put("reactions", prior.get("reactions"))
                rows[at] = item
            }
        }
        "set_reactions" -> {
            val row = rows.firstOrNull { it.optString("id") == change.getString("id") }
            if (row != null && (row.optString("type") == "user" ||
                    row.optString("type") == "dot" && !row.optBoolean("failed") &&
                    row.optString("groupStatus", "COMPLETED") == "COMPLETED")) {
                rows[rows.indexOf(row)] = JSONObject(row.toString()).put("reactions", change.getJSONArray("reactions"))
            }
        }
        "remove" -> rows.removeAll { it.optString("id") == change.getString("id") }
        "clear" -> rows.clear()
        "cancel_group" -> Unit
        else -> error("Unknown Dot history operation")
    }
    return JSONArray(rows.takeLast(500))
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

private fun combinedIds(a: JSONArray?, b: JSONArray?): JSONArray {
    val ids = linkedSetOf<String>()
    for (arr in listOfNotNull(a, b)) for (i in 0 until arr.length()) ids += arr.optString(i)
    return JSONArray(ids.toList())
}

internal sealed interface DotHistoryIntent {
    fun json(): JSONObject

    data class Upsert(val item: TeamDotThreadItem) : DotHistoryIntent {
        override fun json() = JSONObject().put("kind", "upsert").put("item", encodeDotHistoryItem(item))
    }
    data class EnqueueGroup(val item: TeamDotThreadItem.UserBubble, val payload: GroupWavePayload, val visible: Boolean) : DotHistoryIntent {
        override fun json() = JSONObject().put("kind", "enqueue_group").put("item", encodeDotHistoryItem(item)).put("visible", visible)
    }
    data object CancelGroup : DotHistoryIntent {
        override fun json() = JSONObject().put("kind", "cancel_group")
    }
    data class SetReactions(val id: String, val reactions: List<TeamDotReaction>) : DotHistoryIntent {
        override fun json() = JSONObject().put("kind", "set_reactions").put("id", id)
            .put("reactions", encodeDotReactions(reactions))
    }
    data class Remove(val id: String) : DotHistoryIntent {
        override fun json() = JSONObject().put("kind", "remove").put("id", id)
    }
    data object Clear : DotHistoryIntent {
        override fun json() = JSONObject().put("kind", "clear")
    }
}

/** Public delivery payloads share the message codec, never host-only reactions. */
internal fun encodeDotDispatchItem(item: TeamDotThreadItem): JSONObject =
    encodeDotHistoryItem(item.withMessageReactions(emptyList()))

internal fun encodeDotHistoryItem(item: TeamDotThreadItem): JSONObject {
    val obj = JSONObject()
    when (item) {
        is TeamDotThreadItem.UserBubble -> {
            obj.put("type", "user")
            obj.put("id", item.id)
            obj.put("text", item.text)
            obj.put("ts", item.timestampMs)
            obj.put("fromVoice", item.fromVoice)
            item.replyTo?.let { r ->
                obj.put("replyTo", JSONObject().apply {
                    put("messageId", r.messageId)
                    put("senderName", r.senderName)
                    put("snippet", r.snippet)
                    r.groupMemberId?.let { put("groupMemberId", it) }
                    r.senderAgent?.let { put("senderAgent", it.name) }
                })
            }
            if (item.attachments.isNotEmpty()) {
                obj.put("attachments", JSONArray().apply {
                    item.attachments.forEach { a ->
                        put(JSONObject().apply {
                            put("id", a.id)
                            put("name", a.name)
                            if (a.path.isNotBlank()) put("path", a.path)
                            if (a.isImage) put("isImage", true)
                            a.localUri?.let { put("localUri", it) }
                            if (a.size > 0L) put("size", a.size)
                            a.mimeType?.let { put("mimeType", it) }
                            if (a.reference) put("reference", true)
                            a.videoAsset?.let { put("videoAsset", it.toJson()) }
                        })
                    }
                })
            }
            if (item.reactions.isNotEmpty()) obj.put("reactions", encodeDotReactions(item.reactions))
        }
        is TeamDotThreadItem.DotBubble -> {
            obj.put("type", "dot")
            obj.put("id", item.id)
            obj.put("text", item.text)
            obj.put("ts", item.timestampMs)
            obj.put("isAck", item.isAck)
            obj.put("isCallSummary", item.isCallSummary)
            obj.put("callDurationSec", item.callDurationSec)
            item.groupMemberId?.let { obj.put("groupMemberId", it) }
            item.senderMembershipId?.takeIf { it.isNotBlank() }?.let { obj.put("senderMembershipId", it) }
            item.senderAgent?.let { obj.put("senderAgent", it.name) }
            item.senderName?.let { obj.put("senderName", it) }
            if (item.groupStatus != GroupBubbleStatus.COMPLETED) obj.put("groupStatus", item.groupStatus.name)
            item.errorReason?.let { obj.put("errorReason", it) }
            if (item.failed) obj.put("failed", true)
            if (item.executionTools.isNotEmpty()) obj.put("executionTools", encodeDotExecutionTools(item.executionTools))
            item.soloContextReceipt?.let { obj.put("soloContextReceipt", it) }
            item.replyTo?.let { r ->
                obj.put("replyTo", JSONObject().apply {
                    put("messageId", r.messageId)
                    put("senderName", r.senderName)
                    put("snippet", r.snippet)
                    r.groupMemberId?.let { put("groupMemberId", it) }
                    r.senderAgent?.let { put("senderAgent", it.name) }
                })
            }
            if (item.reactions.isNotEmpty()) obj.put("reactions", encodeDotReactions(item.reactions))
        }
        is TeamDotThreadItem.TopicDivider -> {
            obj.put("type", "topic_divider")
            obj.put("id", item.id)
            obj.put("ts", item.timestampMs)
        }
        is TeamDotThreadItem.SystemNotice -> {
            obj.put("type", "system_notice")
            obj.put("id", item.id)
            obj.put("ts", item.timestampMs)
            obj.put("text", item.text)
            if (item.kind != SystemNoticeKind.INFO) obj.put("kind", item.kind.name)
        }
    }
    return obj
}

private fun encodeDotReactions(reactions: List<TeamDotReaction>): JSONArray = JSONArray().apply {
    reactions.forEach { r ->
        put(JSONObject().apply {
            put("emoji", r.emoji)
            put("count", r.count.coerceAtLeast(1))
            put("mine", r.mine)
        })
    }
}
