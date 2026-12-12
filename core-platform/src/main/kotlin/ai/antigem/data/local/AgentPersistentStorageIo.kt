package ai.antigem.data.local

import ai.antigem.data.local.AgentPersistentStorage.AgentScope
import ai.antigem.data.local.AgentPersistentStorage.MigrationReceipt
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

internal fun AgentPersistentStorage.migrateFileNonDestructiveImpl(
    sourceFile: File,
    targetFile: File,
    receiptFile: File,
    lockFile: File,
    onFailure: ((Exception) -> Unit)? = null,
): MigrationReceipt? {
    if (!sourceFile.isFile || Files.isSymbolicLink(sourceFile.toPath())) return null
    val sourceCanonical = runCatching { sourceFile.canonicalFile }.getOrNull() ?: return null
    val targetParent = targetFile.parentFile ?: return null
    val targetCanonical = File(runCatching { ensurePrivateDir(targetParent).canonicalFile }.getOrNull() ?: return null, targetFile.name)
    if (sourceCanonical == targetCanonical) return null

    return withLockFile(lockFile) {
        if (isReceiptVerified(receiptFile)) return@withLockFile null
        val src = sourceCanonical.toPath()
        val dst = targetCanonical.toPath()
        try {
            var copied = 0
            var skipped = 0
            var totalBytes = 0L
            val verified = if (Files.exists(dst, NOFOLLOW_LINKS)) {
                skipped = 1
                true
            } else {
                val temp = Files.createTempFile(targetCanonical.parentFile.toPath(), ".agclio-mig-", ".tmp")
                try {
                    val srcDigest = copyWithSha256(src, temp)
                    val dstDigest = fileSha256(temp)
                    if (srcDigest != dstDigest || Files.size(temp) != Files.size(src)) {
                        throw IOException("Migration checksum mismatch for ${sourceCanonical.name}")
                    }
                    Files.move(temp, dst, ATOMIC_MOVE, REPLACE_EXISTING)
                    runCatching { Files.setLastModifiedTime(dst, Files.getLastModifiedTime(src, NOFOLLOW_LINKS)) }
                    copied = 1
                    totalBytes = Files.size(dst)
                    Files.isRegularFile(dst, NOFOLLOW_LINKS) &&
                        Files.size(dst) == Files.size(src) &&
                        fileSha256(dst) == fileSha256(src)
                } finally {
                    runCatching { Files.deleteIfExists(temp) }
                }
            }
            val receipt = MigrationReceipt(
                sourcePath = sourceCanonical.absolutePath,
                targetPath = targetCanonical.absolutePath,
                copiedFiles = copied,
                skippedFiles = skipped,
                totalBytes = totalBytes,
                verified = verified,
                sourcePreserved = true,
                migratedAt = System.currentTimeMillis(),
            )
            writeReceiptAtomically(receiptFile, receipt)
            receipt
        } catch (failure: Exception) {
            onFailure?.invoke(failure)
            val failedReceipt = MigrationReceipt(
                sourcePath = sourceCanonical.absolutePath,
                targetPath = targetCanonical.absolutePath,
                copiedFiles = 0,
                skippedFiles = 0,
                totalBytes = 0L,
                verified = false,
                sourcePreserved = true,
                migratedAt = System.currentTimeMillis(),
            )
            runCatching { writeReceiptAtomically(receiptFile, failedReceipt) }
            failedReceipt
        }
    }
}

internal fun <T> AgentPersistentStorage.withAgentLockImpl(
    context: Context,
    scope: AgentScope,
    profile: String = activeProfile(context),
    action: () -> T,
): T = withFileLock(context, "${scope.dirName}-${normalizeProfile(profile)}", action)

private fun <T> AgentPersistentStorage.withFileLock(context: Context, lockName: String, action: () -> T): T {
    val locksDir = ensurePrivateDir(File(hostRoot(context), "locks"))
    val lockFile = File(locksDir, "$lockName.lock")
    RandomAccessFile(lockFile, "rw").use { raf ->
        val channel: FileChannel = raf.channel
        var lock: FileLock? = null
        try {
            lock = channel.lock()
            return action()
        } finally {
            runCatching { lock?.release() }
        }
    }
}

internal fun AgentPersistentStorage.migrateTreeNonDestructiveImpl(
    sourceDir: File,
    targetDir: File,
    receiptFile: File,
    lockFile: File,
    onFailure: ((Exception) -> Unit)? = null,
): MigrationReceipt? {
    if (!sourceDir.isDirectory || Files.isSymbolicLink(sourceDir.toPath())) return null
    val sourceCanonical = runCatching { sourceDir.canonicalFile }.getOrNull() ?: return null
    val targetCanonical = runCatching { ensurePrivateDir(targetDir).canonicalFile }.getOrNull() ?: return null
    if (sourceCanonical == targetCanonical) return null

    return withLockFile(lockFile) {
        if (isReceiptVerified(receiptFile)) return@withLockFile null
        val sourceRoot = sourceCanonical.toPath()
        val targetRoot = targetCanonical.toPath()
        var copied = 0
        var skipped = 0
        var totalBytes = 0L
        val copiedPairs = mutableListOf<Pair<Path, Path>>()
        val copiedRelPaths = HashSet<Path>()
        val skippedRelPaths = HashSet<Path>()
        val deferredSidecars = mutableListOf<Triple<Path, Path, BasicFileAttributes>>()

        fun copyRegularFile(file: Path, rel: Path, attrs: BasicFileAttributes) {
            val dest = targetRoot.resolve(rel)
            if (Files.exists(dest, NOFOLLOW_LINKS)) {
                skipped++
                skippedRelPaths.add(rel)
                return
            }
            dest.parent?.let { if (Files.notExists(it, NOFOLLOW_LINKS)) Files.createDirectories(it) }
            val temp = Files.createTempFile(dest.parent, ".agclio-mig-", ".tmp")
            try {
                val srcDigest = copyWithSha256(file, temp)
                val destDigest = fileSha256(temp)
                if (srcDigest != destDigest || Files.size(temp) != Files.size(file)) {
                    throw IOException("Migration checksum mismatch for $rel")
                }
                Files.move(temp, dest, ATOMIC_MOVE, REPLACE_EXISTING)
                runCatching { Files.setLastModifiedTime(dest, attrs.lastModifiedTime()) }
                copied++
                totalBytes += Files.size(dest)
                copiedPairs.add(file to dest)
                copiedRelPaths.add(rel)
            } finally {
                runCatching { Files.deleteIfExists(temp) }
            }
        }

        try {
            Files.walkFileTree(sourceRoot, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                    val rel = sourceRoot.relativize(dir)
                    val dest = if (rel.toString().isEmpty()) targetRoot else targetRoot.resolve(rel)
                    if (Files.notExists(dest, NOFOLLOW_LINKS)) {
                        Files.createDirectories(dest)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val rel = sourceRoot.relativize(file)
                    // Defer SQLite sidecars (-wal/-shm/-journal) until after their base DB is resolved
                    // so we never graft a legacy sidecar onto an already-existing target database.
                    if (sqliteBasePath(rel) != null) {
                        deferredSidecars.add(Triple(file, rel, attrs))
                        return FileVisitResult.CONTINUE
                    }
                    copyRegularFile(file, rel, attrs)
                    return FileVisitResult.CONTINUE
                }
            })

            for ((sidecarFile, sidecarRel, sidecarAttrs) in deferredSidecars) {
                val baseRel = sqliteBasePath(sidecarRel) ?: continue
                val targetBase = targetRoot.resolve(baseRel)
                val targetAlreadyHadBase = baseRel in skippedRelPaths ||
                    (baseRel !in copiedRelPaths && Files.exists(targetBase, NOFOLLOW_LINKS))
                if (targetAlreadyHadBase) {
                    skipped++
                    continue
                }
                copyRegularFile(sidecarFile, sidecarRel, sidecarAttrs)
            }

            val allVerified = copiedPairs.all { (src, dst) ->
                Files.isRegularFile(dst, NOFOLLOW_LINKS) &&
                    Files.size(dst) == Files.size(src) &&
                    fileSha256(dst) == fileSha256(src)
            }
            val receipt = MigrationReceipt(
                sourcePath = sourceCanonical.absolutePath,
                targetPath = targetCanonical.absolutePath,
                copiedFiles = copied,
                skippedFiles = skipped,
                totalBytes = totalBytes,
                verified = allVerified,
                sourcePreserved = true,
                migratedAt = System.currentTimeMillis(),
            )
            writeReceiptAtomically(receiptFile, receipt)
            receipt
        } catch (failure: Exception) {
            onFailure?.invoke(failure)
            val failedReceipt = MigrationReceipt(
                sourcePath = sourceCanonical.absolutePath,
                targetPath = targetCanonical.absolutePath,
                copiedFiles = copied,
                skippedFiles = skipped,
                totalBytes = totalBytes,
                verified = false,
                sourcePreserved = true,
                migratedAt = System.currentTimeMillis(),
            )
            runCatching { writeReceiptAtomically(receiptFile, failedReceipt) }
            failedReceipt
        }
    }
}

private fun <T> AgentPersistentStorage.withLockFile(lockFile: File, action: () -> T): T {
    lockFile.parentFile?.let { ensurePrivateDir(it) }
    RandomAccessFile(lockFile, "rw").use { raf ->
        val channel: FileChannel = raf.channel
        var lock: FileLock? = null
        try {
            lock = channel.lock()
            return action()
        } finally {
            runCatching { lock?.release() }
        }
    }
}

internal fun AgentPersistentStorage.sqliteBasePathImpl(relativePath: Path): Path? {
    val name = relativePath.fileName?.toString() ?: return null
    val suffix = SQLITE_SIDECAR_SUFFIXES.firstOrNull { name.endsWith(it) && name.length > it.length }
        ?: return null
    val baseName = name.removeSuffix(suffix)
    return relativePath.parent?.resolve(baseName) ?: relativePath.fileSystem.getPath(baseName)
}

internal fun AgentPersistentStorage.runtimeMigrationDoneFileImpl(migrationsDir: File, runtimeKey: String, profile: String): File =
    File(migrationsDir, "done-${sha256Hex("$runtimeKey:$profile").take(24)}.ok")

internal fun AgentPersistentStorage.isRuntimeMigrationDoneImpl(migrationsDir: File, runtimeKey: String, profile: String): Boolean {
    val key = "$runtimeKey:$profile"
    if (completedRuntimeMigrations[key] == true) return true
    val done = runtimeMigrationDoneFile(migrationsDir, runtimeKey, profile).isFile
    if (done) completedRuntimeMigrations[key] = true
    return done
}

internal fun AgentPersistentStorage.markRuntimeMigrationDoneImpl(migrationsDir: File, runtimeKey: String, profile: String) {
    ensurePrivateDir(migrationsDir)
    val marker = runtimeMigrationDoneFile(migrationsDir, runtimeKey, profile)
    val temp = Files.createTempFile(migrationsDir.toPath(), ".done-", ".tmp")
    try {
        Files.write(temp, "ok\n".toByteArray(Charsets.UTF_8))
        Files.move(temp, marker.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        completedRuntimeMigrations["$runtimeKey:$profile"] = true
    } finally {
        runCatching { Files.deleteIfExists(temp) }
    }
}

internal fun AgentPersistentStorage.rewriteCodexStateRolloutPathsImpl(
    targetCodexDir: File,
    legacyPrefixes: List<String>,
    canonicalGuestCodexDir: String,
): Int {
    val dbFile = File(targetCodexDir, "state_5.sqlite")
    if (!dbFile.isFile || legacyPrefixes.isEmpty()) return 0
    val canonicalPrefix = canonicalGuestCodexDir.trimEnd('/') + "/"
    return runCatching {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            dbFile.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        db.use { sqlite ->
            val hasColumn = sqlite.rawQuery("PRAGMA table_info(threads)", null).use { cursor ->
                var found = false
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIdx >= 0 && cursor.getString(nameIdx) == "rollout_path") {
                        found = true
                        break
                    }
                }
                found
            }
            if (!hasColumn) return@use 0

            var updated = 0
            sqlite.beginTransaction()
            try {
                val stmt = sqlite.compileStatement(
                    "UPDATE threads SET rollout_path = ? || substr(rollout_path, ?) WHERE rollout_path LIKE ? ESCAPE '\\'"
                )
                stmt.use { statement ->
                    for (rawPrefix in legacyPrefixes) {
                        val oldPrefix = rawPrefix.trimEnd('/') + "/"
                        if (oldPrefix == canonicalPrefix) continue
                        val likePattern = oldPrefix
                            .replace("\\", "\\\\")
                            .replace("%", "\\%")
                            .replace("_", "\\_") + "%"
                        statement.clearBindings()
                        statement.bindString(1, canonicalPrefix)
                        statement.bindLong(2, (oldPrefix.length + 1).toLong())
                        statement.bindString(3, likePattern)
                        updated += statement.executeUpdateDelete()
                    }
                }
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }
            if (updated > 0) {
                runCatching { sqlite.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
            }
            updated
        }
    }.onFailure { err ->
        runCatching { Log.w(TAG, "Skipped Codex state_5.sqlite rollout_path rewrite: ${err.message}") }
    }.getOrDefault(0)
}

internal fun AgentPersistentStorage.isReceiptVerifiedImpl(receiptFile: File): Boolean = runCatching {
    if (!receiptFile.isFile) return false
    Regex("\"verified\"\\s*:\\s*true").containsMatchIn(receiptFile.readText(Charsets.UTF_8))
}.getOrDefault(false)

private fun jsonEscape(value: String): String = buildString(value.length + 2) {
    append('"')
    value.forEach { ch ->
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
    append('"')
}

private fun AgentPersistentStorage.writeReceiptAtomically(receiptFile: File, receipt: MigrationReceipt) {
    val parent = receiptFile.parentFile ?: return
    ensurePrivateDir(parent)
    val payload = buildString {
        append("{\n")
        append("  \"source_path\": ").append(jsonEscape(receipt.sourcePath)).append(",\n")
        append("  \"target_path\": ").append(jsonEscape(receipt.targetPath)).append(",\n")
        append("  \"copied_files\": ").append(receipt.copiedFiles).append(",\n")
        append("  \"skipped_files\": ").append(receipt.skippedFiles).append(",\n")
        append("  \"total_bytes\": ").append(receipt.totalBytes).append(",\n")
        append("  \"verified\": ").append(receipt.verified).append(",\n")
        append("  \"source_preserved\": ").append(receipt.sourcePreserved).append(",\n")
        append("  \"migrated_at\": ").append(receipt.migratedAt).append("\n")
        append("}")
    }
    val temp = Files.createTempFile(parent.toPath(), ".receipt-", ".tmp")
    try {
        Files.write(temp, payload.toByteArray(Charsets.UTF_8))
        Files.move(temp, receiptFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        runCatching { Files.deleteIfExists(temp) }
    }
}

internal fun AgentPersistentStorage.ensurePrivateDir(dir: File): File {
    val path = dir.toPath()
    if (Files.notExists(path, NOFOLLOW_LINKS)) {
        Files.createDirectories(path)
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        }
    }
    require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Unsafe persistent directory: ${dir.name}" }
    return dir
}

private fun copyWithSha256(src: Path, dst: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    Files.newInputStream(src, NOFOLLOW_LINKS).use { input ->
        Files.newOutputStream(dst).use { output ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
        }
    }
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

private fun fileSha256(file: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            md.update(buffer, 0, read)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal fun AgentPersistentStorage.sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
