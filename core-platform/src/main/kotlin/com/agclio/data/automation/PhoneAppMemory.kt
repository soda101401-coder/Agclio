package com.agclio.data.automation

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-package reusable app operating notes (navigation paths, direct intents/URIs, recurring quirks).
 * Backed by an in-memory map for <1ms reads on the automation hot path and persisted per package as JSON.
 */
internal class PhoneAppNoteStore(
    private val dir: File,
    private val versionOf: (String) -> String,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    data class Note(
        val id: Int,
        val text: String,
        val appVersion: String,
        val updatedAtMs: Long,
    )

    private class Bucket(
        var nextId: Int = 0,
        val notes: MutableList<Note> = mutableListOf(),
    )

    private val cache = ConcurrentHashMap<String, Bucket>()
    private val shownLock = Any()
    private val shownTurns = object : LinkedHashMap<String, MutableSet<String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableSet<String>>?): Boolean =
            size > MAX_TRACKED_TURNS
    }

    fun save(pkg: String, rawText: String): Note {
        val cleanPkg = normalizePackage(pkg)
        val cleanText = normalizeText(rawText)
        require(cleanPkg != null) { "Provide a valid app package name." }
        require(cleanText.isNotEmpty()) { "Provide a concise non-empty note." }
        val version = runCatching { versionOf(cleanPkg) }.getOrDefault("")
        val now = nowMs()
        val bucket = bucketFor(cleanPkg)
        val saved = synchronized(bucket) {
            val existing = bucket.notes.indexOfFirst { it.text == cleanText }
            if (existing >= 0) {
                val updated = bucket.notes[existing].copy(appVersion = version, updatedAtMs = now)
                bucket.notes.removeAt(existing)
                bucket.notes.add(updated)
                updated
            } else {
                val created = Note(++bucket.nextId, cleanText, version, now)
                bucket.notes.add(created)
                while (bucket.notes.size > MAX_NOTES) bucket.notes.removeAt(0)
                created
            }
        }
        persist(cleanPkg, bucket)
        return saved
    }

    fun delete(pkg: String, id: Int): Boolean {
        val cleanPkg = normalizePackage(pkg) ?: return false
        val bucket = bucketFor(cleanPkg)
        val removed = synchronized(bucket) { bucket.notes.removeAll { it.id == id } }
        if (removed) persist(cleanPkg, bucket)
        return removed
    }

    fun notes(pkg: String): List<Note> {
        val cleanPkg = normalizePackage(pkg) ?: return emptyList()
        val bucket = bucketFor(cleanPkg)
        return synchronized(bucket) { bucket.notes.toList() }
    }

    fun listSummary(pkg: String?): String {
        val target = pkg?.trim().orEmpty()
        if (target.isNotEmpty()) {
            val cleanPkg = normalizePackage(target) ?: return "Invalid package name."
            return formatBlock(cleanPkg, notes(cleanPkg)) ?: "No saved notes for $cleanPkg."
        }
        val pkgs = knownPackages()
        if (pkgs.isEmpty()) return "No saved app notes."
        return pkgs.joinToString("\n") { p ->
            val count = notes(p).size
            "$p ($count)"
        }
    }

    fun injectBlock(pkg: String?, turnKey: String, force: Boolean = false): String? {
        val cleanPkg = normalizePackage(pkg) ?: return null
        val list = notes(cleanPkg)
        if (list.isEmpty()) return null
        synchronized(shownLock) {
            val set = shownTurns.getOrPut(turnKey) { Collections.synchronizedSet(linkedSetOf()) }
            if (!force && cleanPkg in set) return null
            set.add(cleanPkg)
        }
        return formatBlock(cleanPkg, list)
    }

    private fun formatBlock(pkg: String, list: List<Note>): String? {
        if (list.isEmpty()) return null
        val currentVersion = runCatching { versionOf(pkg) }.getOrDefault("")
        val header = if (currentVersion.isNotEmpty()) "[App notes: $pkg v$currentVersion]" else "[App notes: $pkg]"
        val lines = list.map { note ->
            val drift = if (note.appVersion.isNotEmpty() && note.appVersion != currentVersion) " (v${note.appVersion})" else ""
            "#${note.id}$drift ${note.text}"
        }
        return (listOf(header) + lines).joinToString("\n")
    }

    private fun bucketFor(pkg: String): Bucket = cache.computeIfAbsent(pkg) { loadFromDisk(pkg) }

    private fun fileFor(pkg: String): File = File(dir, "$pkg.json")

    private fun loadFromDisk(pkg: String): Bucket {
        val file = fileFor(pkg)
        if (!file.isFile) return Bucket()
        return runCatching {
            val json = JSONObject(file.readText())
            val bucket = Bucket(nextId = json.optInt("next_id", 0))
            val arr = json.optJSONArray("notes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optInt("id", 0)
                    val text = normalizeText(o.optString("text"))
                    if (id > 0 && text.isNotEmpty()) {
                        bucket.notes.add(Note(id, text, o.optString("app_version"), o.optLong("updated_at_ms")))
                        if (id > bucket.nextId) bucket.nextId = id
                    }
                }
            }
            bucket
        }.getOrDefault(Bucket())
    }

    private fun persist(pkg: String, bucket: Bucket) {
        val snapshot = synchronized(bucket) { bucket.nextId to bucket.notes.toList() }
        runCatching {
            val file = fileFor(pkg)
            if (snapshot.second.isEmpty()) {
                file.delete()
                return
            }
            dir.mkdirs()
            val arr = JSONArray()
            snapshot.second.forEach { n ->
                arr.put(JSONObject()
                    .put("id", n.id)
                    .put("text", n.text)
                    .put("app_version", n.appVersion)
                    .put("updated_at_ms", n.updatedAtMs))
            }
            val payload = JSONObject()
                .put("package", pkg)
                .put("next_id", snapshot.first)
                .put("notes", arr)
                .toString()
            val tmp = File(dir, "$pkg.json.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                tmp.delete()
            }
        }
    }

    private fun knownPackages(): List<String> {
        val out = linkedSetOf<String>()
        cache.forEach { (pkg, bucket) -> if (synchronized(bucket) { bucket.notes.isNotEmpty() }) out.add(pkg) }
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            val pkg = f.name.removeSuffix(".json")
            if (normalizePackage(pkg) != null && notes(pkg).isNotEmpty()) out.add(pkg)
        }
        return out.sorted()
    }

    companion object {
        const val MAX_NOTES = 10
        const val MAX_NOTE_LEN = 240
        private const val MAX_TRACKED_TURNS = 64
        private val PACKAGE_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

        fun normalizePackage(raw: String?): String? =
            raw?.trim()?.takeIf { it.length <= 160 && PACKAGE_RE.matches(it) }

        fun normalizeText(raw: String): String =
            raw.replace(Regex("[\\r\\n\\t]+"), " ").replace(Regex(" {2,}"), " ").trim().take(MAX_NOTE_LEN)
    }
}

internal object PhoneAppMemory {
    @Volatile private var store: PhoneAppNoteStore? = null

    private fun instance(context: Context): PhoneAppNoteStore = store ?: synchronized(this) {
        store ?: run {
            val app = context.applicationContext
            PhoneAppNoteStore(File(app.filesDir, "phone_app_notes"), { pkg ->
                runCatching { app.packageManager.getPackageInfo(pkg, 0).versionName.orEmpty() }.getOrDefault("")
            }).also { store = it }
        }
    }

    fun injectBlock(context: Context, pkg: String?, turnKey: String, force: Boolean = false): String? =
        instance(context).injectBlock(pkg, turnKey, force)

    fun withNotes(context: Context, pkg: String?, turnKey: String, body: String, force: Boolean = false): String =
        injectBlock(context, pkg, turnKey, force)?.let { "$it\n$body" } ?: body

    fun handleTool(context: Context, args: JSONObject, fallbackPackage: String? = null): JSONObject {
        val action = args.optString("action").trim().lowercase()
        val pkg = args.optString("package").trim().ifEmpty { fallbackPackage.orEmpty() }
        val s = instance(context)
        return try {
            when (action) {
                "save" -> {
                    val saved = s.save(pkg, args.optString("text"))
                    ok("Saved note #${saved.id} for $pkg.")
                }
                "delete" -> {
                    val id = args.optInt("id", -1)
                    require(id > 0) { "Provide note id to delete." }
                    if (s.delete(pkg, id)) ok("Deleted note #$id for $pkg.")
                    else err("Note #$id not found for $pkg.")
                }
                "list" -> ok(s.listSummary(args.optString("package").trim().ifEmpty { null }))
                else -> err("Use action: save, list, or delete.")
            }
        } catch (e: IllegalArgumentException) {
            err(e.message ?: "Invalid app note arguments.")
        }
    }

    private fun ok(text: String) = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
    private fun err(text: String) = ok(text).put("isError", true)
}
