package ai.antigem.data.local

import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Application file exchange for the historical AGY native archive format.
 * Caller owns the stopped Rust Hub generation and environment lease.
 * Does not read authentication files or overwrite existing conversations.
 */
object AgyNativeConversationArchive {
    private const val MAX_ARCHIVE = 128 * 1024 * 1024
    private const val MAX_EXPANDED = 512L * 1024 * 1024
    private const val MAX_ENTRIES = 20_000
    private val privateDir = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
    data class Export(val title: String, val bytes: ByteArray)
    data class Restored(val id: String, val title: String, val timestamp: String, val steps: Int)

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte() &&
            ((bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) ||
                (bytes[2] == 5.toByte() && bytes[3] == 6.toByte()))

    private fun exists(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun directory(file: File, create: Boolean = false): File {
        if (create && !exists(file)) Files.createDirectory(file.toPath(), privateDir)
        check(file.absoluteFile == file.canonicalFile && file.isDirectory) { "Redirected or missing AGY directory" }
        check(OsConstants.S_ISDIR(Os.lstat(file.path).st_mode)) { "Invalid AGY directory" }
        return file
    }

    private fun regular(file: File): File {
        val stat = Os.lstat(file.path)
        check(file.absoluteFile == file.canonicalFile &&
            OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L) { "Invalid AGY archive file" }
        return file
    }

    private fun root(home: File): File = directory(File(directory(File(directory(home), ".gemini")), "antigravity-cli"))

    private fun paths(id: String): List<String> {
        require(idPattern.matches(id)) { "Invalid conversation ID" }
        return listOf("conversations/$id.db", "conversations/$id.db-wal",
            "conversations/$id.db-shm", "brain/$id", "annotations/$id.pbtxt")
    }

    internal fun entryOwner(name: String): String? {
        require(name.length <= 4096 && !name.startsWith("/") && '\\' !in name)
        val parts = name.removeSuffix("/").split('/')
        require(parts.size <= 64 && parts.all { it.isNotEmpty() && it != "." && it != ".." })
        if (parts.size == 1 && parts[0] in setOf("conversations", "brain", "annotations")) return null
        val id = when (parts.first()) {
            "conversations" -> {
                require(parts.size == 2)
                val suffix = listOf(".db-wal", ".db-shm", ".db").firstOrNull { parts[1].endsWith(it) }
                    ?: error("Unsupported conversation database")
                parts[1].removeSuffix(suffix)
            }
            "annotations" -> {
                require(parts.size == 2 && parts[1].endsWith(".pbtxt"))
                parts[1].removeSuffix(".pbtxt")
            }
            "brain" -> { require(parts.size >= 2); parts[1] }
            else -> error("Unexpected archive entry")
        }
        require(idPattern.matches(id))
        return id
    }

    private class Budget {
        private val buffer = ByteArray(64 * 1024)
        private var remaining = MAX_EXPANDED
        private var entries = MAX_ENTRIES
        fun entry() { check(entries-- > 0) { "Too many archive entries" } }
        fun copy(input: InputStream, output: OutputStream) {
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                remaining -= n
                check(remaining >= 0) { "Archive expanded size limit exceeded" }
                output.write(buffer, 0, n)
            }
        }
    }

    private class LimitedBytes : ByteArrayOutputStream() {
        override fun write(b: Int) {
            check(count < MAX_ARCHIVE) { "Archive size limit exceeded" }
            super.write(b)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            check(len <= MAX_ARCHIVE - count) { "Archive size limit exceeded" }
            super.write(b, off, len)
        }
    }

    private fun timestamp(pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun nativeTitle(root: File, id: String): String {
        val title = File(root, "brain/$id/custom_title.txt")
        return if (exists(title)) regular(title).inputStream().use {
            val bytes = ByteArray(4096)
            val n = it.read(bytes)
            if (n > 0) String(bytes, 0, n, Charsets.UTF_8).trim().take(200) else ""
        }.ifBlank { id.take(8) } else id.take(8)
    }

    fun export(home: File, id: String): Export {
        val root = root(home)
        val members = paths(id)
        for (name in listOf("conversations", "brain", "annotations")) {
            val dir = File(root, name)
            if (exists(dir)) directory(dir)
        }
        check(exists(File(root, members[0])) || exists(File(root, members[3]))) { "Conversation not found" }
        if (exists(File(root, members[3]))) directory(File(root, members[3]))
        val title = nativeTitle(root, id)
        val bytes = LimitedBytes()
        val budget = Budget()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JSONObject().put("version", 1).put("format", "antigem_chat_archive")
                .put("conversation_id", id).put("title", title)
                .put("exported_at", timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'")).toString().toByteArray())
            zip.closeEntry()
            fun add(file: File, name: String, depth: Int) {
                check(depth <= 64 && entryOwner(name) == id)
                budget.entry()
                if (file.isDirectory) {
                    directory(file)
                    zip.putNextEntry(ZipEntry("$name/"))
                    zip.closeEntry()
                    for (child in checkNotNull(file.listFiles())) add(child, "$name/${child.name}", depth + 1)
                } else {
                    regular(file)
                    zip.putNextEntry(ZipEntry(name))
                    file.inputStream().use { budget.copy(it, zip) }
                    zip.closeEntry()
                }
            }
            for (member in members) {
                val file = File(root, member)
                if (exists(file)) add(file, member, 1)
            }
        }
        return Export(title, bytes.toByteArray())
    }

    private fun stageDirectory(root: File, parent: File) {
        if (parent == root) return
        check(parent.toPath().startsWith(root.toPath()))
        stageDirectory(root, checkNotNull(parent.parentFile))
        directory(parent, create = true)
    }

    fun restore(home: File, bytes: ByteArray): Restored {
        require(bytes.size in 4..MAX_ARCHIVE && isZip(bytes)) { "Invalid or oversized native archive" }
        val root = root(home)
        val stage = Files.createTempDirectory(root.toPath(), ".agclio-archive-", privateDir).toFile()
        try {
            val input = File(stage, "input.zip")
            input.writeBytes(bytes)
            val extracted = directory(File(stage, "data"), create = true)
            val budget = Budget()
            var id: String? = null
            var manifest: JSONObject? = null
            val seen = HashSet<String>()
            ZipFile(input).use { zip ->
                check(zip.size() <= MAX_ENTRIES)
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    budget.entry()
                    val name = entry.name.removeSuffix("/")
                    check(seen.add(name)) { "Duplicate archive entry" }
                    if (name == "manifest.json") {
                        check(!entry.isDirectory && entry.size in 1..65536)
                        val output = ByteArrayOutputStream()
                        zip.getInputStream(entry).use { stream ->
                            val manifestBytes = ByteArray(65537)
                            var count = 0
                            while (count < manifestBytes.size) {
                                val n = stream.read(manifestBytes, count, manifestBytes.size - count)
                                if (n < 0) break
                                count += n
                            }
                            check(count in 1..65536 && count.toLong() == entry.size) { "Invalid manifest size" }
                            output.write(manifestBytes, 0, count)
                        }
                        manifest = JSONObject(output.toString("UTF-8"))
                        continue
                    }
                    val owner = entryOwner(entry.name)
                    if (owner == null) {
                        check(entry.isDirectory)
                        continue
                    }
                    check(id == null || id == owner) { "Archive contains more than one conversation" }
                    id = owner
                    val target = File(extracted, name)
                    stageDirectory(extracted, checkNotNull(target.parentFile))
                    if (entry.isDirectory) {
                        check(name.startsWith("brain/")) { "Unexpected directory entry" }
                        directory(target, create = true)
                    } else {
                        check(!exists(target))
                        Files.createFile(target.toPath(), PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")))
                        FileOutputStream(target).use { out ->
                            zip.getInputStream(entry).use { budget.copy(it, out) }
                            out.fd.sync()
                        }
                    }
                }
            }
            val conversation = checkNotNull(id) { "No native conversation in archive" }
            manifest?.let {
                check(it.optString("format") == "antigem_chat_archive" &&
                    it.optInt("version") == 1 && it.optString("conversation_id") == conversation) {
                    "Invalid archive manifest"
                }
            }
            val members = paths(conversation)
            val db = File(extracted, members[0])
            val brain = File(extracted, members[3])
            check((exists(db) && db.isFile) || (exists(brain) && brain.isDirectory)) { "Missing conversation payload" }
            check(exists(db) || (!exists(File(extracted, members[1])) &&
                !exists(File(extracted, members[2])))) { "Database sidecar without database" }
            if (exists(brain)) directory(brain)
            val title = manifest?.optString("title")?.trim()?.take(200)?.takeIf { it.isNotBlank() }
                ?: nativeTitle(extracted, conversation)
            val now = timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'")
            val sqlTime = timestamp("yyyy-MM-dd HH:mm:ss.SSS000000+00:00")
            for (name in listOf("conversations", "brain", "annotations")) directory(File(root, name), create = true)
            check(members.none { exists(File(root, it)) }) { "Conversation already exists; not overwritten" }
            val summary = File(root, "conversation_summaries.db")
            for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                val file = File(root, summary.name + suffix)
                if (exists(file)) regular(file)
            }
            val published = ArrayList<File>()
            var commitRequested = false
            SQLiteDatabase.openOrCreateDatabase(summary, null).use { index ->
                index.beginTransaction()
                try {
                    index.execSQL(SCHEMA)
                    index.rawQuery("SELECT 1 FROM conversation_summaries WHERE conversation_id = ? LIMIT 1",
                        arrayOf(conversation)).use { check(!it.moveToFirst()) { "Conversation already indexed; not overwritten" } }
                    index.execSQL("INSERT INTO conversation_summaries (conversation_id, title, preview, last_modified_time, last_user_input_time, workspace_uris, raw_summary) VALUES (?, ?, ?, ?, ?, '', NULL)",
                        arrayOf<Any>(conversation, title, title, sqlTime, sqlTime))
                    for (name in members) {
                        val source = File(extracted, name)
                        if (!exists(source)) continue
                        val destination = File(root, name)
                        // Same-filesystem staged publication. No REPLACE_EXISTING.
                        Files.move(source.toPath(), destination.toPath())
                        published.add(destination)
                    }
                    index.setTransactionSuccessful()
                    commitRequested = true
                } finally {
                    try {
                        index.endTransaction()
                    } finally {
                        // If commit itself is uncertain, keep imported data intact.
                        // Never erase a possibly committed conversation.
                        if (!commitRequested) for (file in published.asReversed()) {
                            check(file.deleteRecursively()) { "Archive rollback incomplete" }
                        }
                    }
                }
            }
            return Restored(conversation, title, now, 1)
        } finally {
            stage.deleteRecursively()
        }
    }

    private const val SCHEMA = """CREATE TABLE IF NOT EXISTS conversation_summaries (
        conversation_id text PRIMARY KEY,
        title text NOT NULL DEFAULT '', preview text NOT NULL DEFAULT '',
        step_count integer NOT NULL DEFAULT 0, last_modified_time datetime NOT NULL,
        workspace_uris text NOT NULL, status text NOT NULL DEFAULT '',
        source text NOT NULL DEFAULT '', project_id text NOT NULL DEFAULT '',
        agent_name text NOT NULL DEFAULT '', parent_conversation_id text NOT NULL DEFAULT '',
        nesting_depth integer NOT NULL DEFAULT 0, battle_id text NOT NULL DEFAULT '',
        winning_conversation_id text NOT NULL DEFAULT '', not_fully_idle numeric NOT NULL DEFAULT false,
        killed numeric NOT NULL DEFAULT false, last_user_input_time datetime NOT NULL,
        last_user_input_step_index integer NOT NULL DEFAULT -1, app_data_dir text NOT NULL DEFAULT '',
        raw_summary BLOB, group_id TEXT NOT NULL DEFAULT '')"""
}
