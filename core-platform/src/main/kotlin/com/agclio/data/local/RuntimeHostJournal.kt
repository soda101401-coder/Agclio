package com.agclio.data.local

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

private const val RETAINED_JOURNAL_RECORDS = 64

/** Small bounded metadata history. No argv, environment or output is stored.
 * A prior owner generation never establishes a live execution. */
internal class RuntimeHostJournal(context: Context) {
    private val lock = Any()
    private val dir = File(context.noBackupFilesDir.canonicalFile, "runtime-host-v1")
    private fun ensureDirectory() {
        require(dir.mkdir() || Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
        require(dir.canonicalFile == dir.absoluteFile)
    }

    fun write(session: RuntimeHostSession) = synchronized(lock) {
        ensureDirectory()
        require(RuntimeHostProtocol.validId(session.requestId) && RuntimeHostProtocol.validId(session.generation))
        val data = JSONObject().put("requestId", session.requestId).put("generation", session.generation)
            .put("environment", session.environment).put("executor", session.executor)
            .put("servicePid", session.servicePid).put("phase", session.phase.name)
            .put("executionId", session.executionId ?: JSONObject.NULL)
            .put("exitCode", session.exitCode ?: JSONObject.NULL)
            .put("kind", session.kind.name).put("rows", session.rows).put("cols", session.cols)
            .put("startedAt", session.startedAt)
            .put("packageAction", session.packageAction ?: JSONObject.NULL)
            .put("packageName", session.packageName ?: JSONObject.NULL)
            .put("runOwned", session.runOwned).put("runProfile", session.runProfile ?: JSONObject.NULL)
            .put("finishedAt", session.finishedAt ?: JSONObject.NULL)
            .toString()
        val path = File(dir, session.requestId + ".json").toPath()
        AtomicFiles.writeTextAtomic(path, data, tempPrefix = ".record-")
        // Retention only of service metadata, never of Rust execution/lease evidence.
        records(skipAtMost = RETAINED_JOURNAL_RECORDS).drop(RETAINED_JOURNAL_RECORDS).forEach { candidate ->
            val old = read(candidate)
            if (old != null && (old.generation != session.generation || !old.phase.active))
                Files.deleteIfExists(candidate.toPath())
        }
    }

    private fun records(skipAtMost: Int = 0): List<File> {
        val files = dir.listFiles() ?: return emptyList()
        if (files.size <= skipAtMost) return emptyList()
        return files.mapNotNull { file ->
            if (!file.name.endsWith(".json") ||
                !RuntimeHostProtocol.validId(file.name.removeSuffix(".json"))) return@mapNotNull null
            val attrs = runCatching {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            }.getOrNull() ?: return@mapNotNull null
            if (!attrs.isRegularFile || attrs.size() !in 1L..8192L) return@mapNotNull null
            file to attrs.lastModifiedTime()
        }.sortedByDescending { it.second }.map { it.first }
    }

    private fun read(file: File): RuntimeHostSession? = runCatching {
        val value = JSONObject(Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use {
            it.readNBytes(8193).also { bytes -> require(bytes.size <= 8192) }.decodeToString()
        })
        val id = value.getString("requestId")
        require(id == file.name.removeSuffix(".json"))
        val generation = value.getString("generation")
        require(RuntimeHostProtocol.validId(generation))
        RuntimeHostSession(id, generation, value.getString("environment").take(128),
            value.getString("executor").take(64), value.getInt("servicePid"),
            RuntimeHostPhase.valueOf(value.getString("phase")),
            value.optString("executionId").takeUnless { value.isNull("executionId") },
            if (value.isNull("exitCode")) null else value.getInt("exitCode"),
            kind = RuntimeHostKind.valueOf(value.optString("kind", "COMMAND")),
            rows = value.optInt("rows", 24), cols = value.optInt("cols", 80),
            startedAt = value.optLong("startedAt", 0),
            packageAction = value.optString("packageAction").takeUnless { value.isNull("packageAction") },
            packageName = value.optString("packageName").takeUnless { value.isNull("packageName") },
            runOwned = value.optBoolean("runOwned"),
            runProfile = value.optString("runProfile").takeUnless { value.isNull("runProfile") },
            finishedAt = value.optLong("finishedAt").takeIf { it > 0 })
    }.getOrNull()

    fun lookup(requestId: String): RuntimeHostSession? = synchronized(lock) {
        if (!RuntimeHostProtocol.validId(requestId)) return@synchronized null
        read(File(dir, "$requestId.json"))
    }

    fun previous(generation: String): List<RuntimeHostSession> = synchronized(lock) {
        ensureDirectory()
        records().take(RETAINED_JOURNAL_RECORDS).mapNotNull(::read).filter { it.generation != generation }.map {
            if (it.phase.active) it.copy(phase = RuntimeHostPhase.LOST, detail = "Previous service generation; cleanup unconfirmed")
            else it
        }
    }
}
