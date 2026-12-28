package com.agclio.data.local

import com.agclio.domain.util.toHexString
import android.content.Context
import android.net.Uri
import android.system.Os
import java.io.File
import java.io.IOException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Private cold backups, deliberately separate from global app backup. A
 * fixed-size manifest header precedes a streaming gzip tar payload. All
 * external archives are untrusted, even if their checksums match. */
object LinuxEnvironmentBackups {
    private const val HEADER = 1024 * 1024
    private const val MAX_FILE = 9L * 1024 * 1024 * 1024
    private const val HEADROOM = 64L * 1024 * 1024
    private val ZERO_PADDING = ByteArray(32 * 1024)
    private val MAGIC = "AGCLXB01".toByteArray(Charsets.US_ASCII)
    private val gate = Mutex()
    private const val SUFFIX = ".agclio-linux"
    private val included = listOf("rootfs", "guest-home", "packages", "dns-metadata")
    private val excluded = LinuxBackupTar.excluded + listOf("IPC", "runtime-state", "global-app-data", "external-mounts")
    private val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    data class Info(val id: String, val distro: LinuxTerminalRuntime, val image: String,
        val createdAt: Long, val entries: Int, val bytes: Long, val archiveBytes: Long,
        val sha256: String, val source: String)
    data class Progress(val phase: String, val bytes: Long = 0, val total: Long? = null,
        val cancellable: Boolean = true)
    private data class Manifest(val info: Info, val dns: JSONObject, val rootMode: Int, val rootTime: Long)

    private fun directory(context: Context): File {
        val dir = File(context.noBackupFilesDir.canonicalFile, "linux-backups-v1")
        if (!dir.mkdir()) require(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
        require(dir.canonicalFile == dir.absoluteFile)
        Os.chmod(dir.path, 448)
        return dir
    }

    private fun file(context: Context, id: String): File {
        require(idPattern.matches(id))
        val f = File(directory(context), id + SUFFIX)
        require(Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS) && f.canonicalFile == f.absoluteFile)
        return f
    }

    private fun sha() = MessageDigest.getInstance("SHA-256")
    private fun hex(value: ByteArray) = value.toHexString()
    private fun digest(value: ByteArray) = sha().digest(value)

    private fun parse(f: File, id: String): Manifest {
        require(Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS))
        val length = f.length()
        require(length in (HEADER + 1L)..MAX_FILE)
        val j = RandomAccessFile(f, "r").use { input ->
            val magic = ByteArray(MAGIC.size).also { input.readFully(it) }
            require(magic.contentEquals(MAGIC)) { "Not an Agclio native Linux backup; external Rootfs is not supported" }
            val count = input.readInt()
            require(count in 1..(HEADER - MAGIC.size - 4 - 32))
            val bytes = ByteArray(count).also { input.readFully(it) }
            val hash = ByteArray(32).also { input.readFully(it) }
            require(MessageDigest.isEqual(hash, digest(bytes))) { "Backup manifest checksum mismatch" }
            // Reserved padding is zero in v1. Reject alternate hidden content.
            val buffer = ByteArray(ZERO_PADDING.size)
            var left = HEADER.toLong() - input.filePointer
            while (left > 0) {
                val n = minOf(left, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, n)
                require(java.util.Arrays.equals(buffer, 0, n, ZERO_PADDING, 0, n))
                left -= n
            }
            JSONObject(bytes.decodeToString())
        }
        require(j.getInt("version") == 1 && j.getString("format") == "tar+gzip" &&
            j.getString("abi") == "arm64-v8a" && j.getString("hardlinkMetadata") == "CLEAR")
        val distro = LinuxTerminalRuntime.entries.singleOrNull { it.container == j.getString("environment") }
            ?: error("Unknown backup distribution")
        require(j.getString("libc") == distro.libc.name) { "Incompatible backup libc" }
        val image = j.getString("image")
        require(LinuxSystemBindings.validInstalledImage(image, distro.image)) { "Unsupported backup image declaration" }
        val bytes = j.getLong("bytes")
        val entries = j.getInt("entries")
        val archiveBytes = j.getLong("archiveBytes")
        val checksum = j.getString("sha256")
        val createdAt = j.getLong("createdAt")
        val source = j.getString("source")
        val rootMode = j.getInt("rootMode")
        val rootTime = j.getLong("rootTime")
        require(bytes in 0..LinuxBackupTar.MAX_BYTES && entries in 1..LinuxBackupTar.MAX_ENTRIES &&
            archiveBytes == length - HEADER && checksum.matches(Regex("[0-9a-f]{64}")) &&
            createdAt > 0 && LinuxInstalledImageReceipt.validSourceMetadata(source) && rootMode in 0..1023)
        require(j.getString("compatibility") == "same-distro-arm64-clear-hardlinks-v1" &&
            j.getJSONArray("included").toString() == JSONArray(included).toString() &&
            j.getJSONArray("excluded").toString() == JSONArray(excluded).toString()) {
            "Unsupported native backup scope"
        }
        val dns = j.getJSONObject("dns")
        LinuxGuestDnsFiles.validateBackupMetadata(dns)
        return Manifest(Info(id, distro, image, createdAt, entries, bytes, archiveBytes, checksum, source),
            dns, rootMode, rootTime)
    }

    private fun header(file: File, j: JSONObject) {
        val bytes = j.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..(HEADER - MAGIC.size - 4 - 32))
        RandomAccessFile(file, "rw").use { out ->
            require(out.length() > HEADER)
            out.seek(0)
            out.write(MAGIC)
            out.writeInt(bytes.size)
            out.write(bytes)
            out.write(digest(bytes))
            out.fd.sync()
        }
    }

    private fun payload(f: File): InputStream = Files.newInputStream(f.toPath(), NOFOLLOW_LINKS).also {
        try {
            var left = HEADER.toLong()
            while (left > 0) {
                val n = it.skip(left)
                require(n > 0) { "Truncated backup header" }
                left -= n
            }
        } catch (failure: Exception) {
            it.close()
            throw failure
        }
    }

    private fun copy(input: InputStream, output: OutputStream?, limit: Long, check: () -> Unit,
        progress: (Long) -> Unit, hash: MessageDigest? = null): Long {
        val buffer = ByteArray(128 * 1024)
        var done = 0L
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0 && n.toLong() <= limit - done) { "Backup exceeds capacity" }
            output?.write(buffer, 0, n)
            hash?.update(buffer, 0, n)
            done += n
            progress(done)
        }
        return done
    }

    private fun verify(f: File, m: Manifest, check: () -> Unit, progress: (Progress) -> Unit) {
        val hash = sha()
        val count = payload(f).use { input ->
            copy(input, null, m.info.archiveBytes, check,
                { progress(Progress("VERIFYING", it, m.info.archiveBytes)) }, hash)
        }
        require(count == m.info.archiveBytes && hex(hash.digest()) == m.info.sha256) { "Backup payload SHA-256 mismatch" }
    }

    private fun inspectTar(f: File, m: Manifest, check: () -> Unit, progress: (Progress) -> Unit) {
        payload(f).use { input ->
            LinuxBackupTar.inspect(input, LinuxBackupTar.Count(m.info.entries, m.info.bytes), check) {
                progress(Progress("VERIFYING", it, m.info.bytes))
            }
        }
    }

    private suspend fun <T> exclusive(context: Context, action: suspend (Context, () -> Unit) -> T): T =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            require(!RuntimeHostService.isRuntimeProcess(app)) { "Backup must be managed by the application" }
            check(gate.tryLock()) { "Another backup operation is active" }
            try {
                val dir = directory(app)
                java.nio.channels.FileChannel.open(File(dir, "backup.lock").toPath(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                    val lease = checkNotNull(channel.tryLock()) { "Another backup process is active" }
                    lease.use {
                        // Only private files explicitly named by our unfinished
                        // catalog transaction are eligible for orphan cleanup.
                        checkNotNull(dir.listFiles()).filter {
                            val id = it.name.removePrefix(".partial-").removeSuffix(".tmp")
                            it.name == ".partial-$id.tmp" && idPattern.matches(id) &&
                                Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
                        }.forEach { Files.deleteIfExists(it.toPath()) }
                        val coroutine = currentCoroutineContext()
                        action(app) { coroutine.ensureActive() }
                    }
                }
            } finally { gate.unlock() }
        }

    private fun publish(context: Context, temp: File, id: String): File {
        val dest = File(directory(context), id + SUFFIX)
        require(Files.notExists(dest.toPath(), NOFOLLOW_LINKS))
        Files.move(temp.toPath(), dest.toPath(), ATOMIC_MOVE)
        syncDirectory(dest.parentFile!!.toPath())
        return dest
    }

    /** Only published files appear in the list. Reading metadata does not
     * assert that the payload has been verified in this invocation. */
    suspend fun list(context: Context): List<Info> = withContext(Dispatchers.IO) {
        val dir = directory(context)
        checkNotNull(dir.listFiles()).mapNotNull { f ->
            val id = f.name.removeSuffix(SUFFIX)
            if (!f.name.endsWith(SUFFIX) || !idPattern.matches(id)) null
            else runCatching { parse(f, id).info }.getOrNull()
        }.sortedByDescending { it.createdAt }
    }

    suspend fun create(context: Context, distro: LinuxTerminalRuntime,
        progress: (Progress) -> Unit): Info = exclusive(context) { app, check ->
        LinuxEnvironmentLease.recoverTickets(app, distro)
        LinuxEnvironmentLease.maintenance(app, distro).use {
            require(!LinuxMaintenanceTransaction.pending(app, distro)) { "Recover interrupted maintenance first" }
            val image = requireNotNull(LinuxEnvironmentManager.installedImage(app, distro)) { "No valid installed image" }
            val root = LinuxEnvironmentManager.rootfs(app, distro).toPath()
            val hardlinkMetadata = LinuxSystemBindings.hardlinkMetadata(root.toFile())
            if (hardlinkMetadata in setOf(
                LinuxSystemBindings.HardlinkMetadata.CREST,
                LinuxSystemBindings.HardlinkMetadata.PROOT,
                LinuxSystemBindings.HardlinkMetadata.BURROW,
                LinuxSystemBindings.HardlinkMetadata.LEGACY,
            )) {
                // Persistent bind sources keep links into the store that the
                // conversion below is about to remove.
                LinuxEnvironmentManager.recoverPersistentLinks(app, distro, "backup")
                LinuxSystemBindings.dematerializeHardlinkMetadata(root.toFile())
            }
            require(LinuxSystemBindings.hardlinkMetadata(root.toFile()) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                "Unsupported hardlink backing; backup refused"
            }
            require(LinuxRootfsIdentity.incompatibility(root.toFile(), distro.libc) == null) { "Guest ABI or loader is invalid" }
            val source = if (LinuxInstalledImageReceipt.present(root.parent))
                LinuxInstalledImageReceipt.source(root.parent, distro) else "local-marker"
            val dns = LinuxGuestDnsFiles.backupMetadata(root.toFile()) {
                app.getSharedPreferences("independent-linux-dns", Context.MODE_PRIVATE).getString(distro.container, null)
            }
            val rootStat = Os.lstat(root.toString())
            val dir = directory(app)
            require(dir.usableSpace >= HEADROOM + HEADER) { "Insufficient backup storage" }
            val id = UUID.randomUUID().toString()
            val temp = Files.createFile(File(dir, ".partial-$id.tmp").toPath(),
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))).toFile()
            try {
                RandomAccessFile(temp, "rw").use { it.setLength(HEADER.toLong()) }
                val hash = sha()
                progress(Progress("BACKING_UP"))
                val count = FileOutputStream(temp, true).use { raw ->
                    val bounded = object : OutputStream() {
                        var written = HEADER.toLong()
                        override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            check()
                            require(len.toLong() <= MAX_FILE - written)
                            raw.write(b, off, len)
                            written += len
                        }
                        override fun flush() = raw.flush()
                        // Outer use owns the descriptor.
                    }
                    LinuxBackupTar.write(root, DigestOutputStream(bounded, hash), check) {
                        progress(Progress("BACKING_UP", it))
                    }.also { raw.fd.sync() }
                }
                val archiveBytes = temp.length() - HEADER
                val j = JSONObject().put("version", 1).put("format", "tar+gzip")
                    .put("environment", distro.container).put("abi", "arm64-v8a").put("libc", distro.libc.name)
                    .put("image", image).put("source", source).put("createdAt", System.currentTimeMillis())
                    .put("entries", count.entries).put("bytes", count.bytes).put("archiveBytes", archiveBytes)
                    .put("sha256", hex(hash.digest())).put("hardlinkMetadata", "CLEAR")
                    .put("included", JSONArray(included))
                    .put("excluded", JSONArray(excluded))
                    .put("compatibility", "same-distro-arm64-clear-hardlinks-v1")
                    .put("rootMode", rootStat.st_mode and 1023).put("rootTime", rootStat.st_mtime * 1000L)
                    .put("dns", dns)
                header(temp, j)
                val m = parse(temp, id)
                verify(temp, m, check, progress)
                inspectTar(temp, m, check, progress)
                check()
                publish(app, temp, id)
                m.info
            } finally { Files.deleteIfExists(temp.toPath()) }
        }
    }

    /** Scope to the provider open call, not local archive parsing or disk writes. */
    private fun <T : java.io.Closeable> documentStream(stage: String, open: () -> T?): T = try {
        open() ?: throw IOException("Document provider returned no stream")
    } catch (failure: SecurityException) {
        throw IOException(LinuxCompatibility.failureDetail("SAF $stage authorization rejected", failure), failure)
    } catch (failure: java.io.FileNotFoundException) {
        throw IOException(LinuxCompatibility.failureDetail("SAF $stage document open failed", failure), failure)
    } catch (failure: IOException) {
        throw IOException(LinuxCompatibility.failureDetail("SAF $stage document open failed", failure), failure)
    }

    suspend fun importBackup(context: Context, uri: Uri, progress: (Progress) -> Unit): Info =
        exclusive(context) { app, check ->
            val dir = directory(app)
            require(dir.usableSpace >= HEADROOM)
            val id = UUID.randomUUID().toString()
            val temp = Files.createFile(File(dir, ".partial-$id.tmp").toPath(),
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))).toFile()
            try {
                documentStream("import") { app.contentResolver.openInputStream(uri) }.use { input ->
                    FileOutputStream(temp).use { output ->
                        copy(input, output, MAX_FILE, check, { progress(Progress("IMPORTING", it)) })
                        output.fd.sync()
                    }
                }
                val m = parse(temp, id)
                verify(temp, m, check, progress)
                inspectTar(temp, m, check, progress)
                check()
                publish(app, temp, id)
                m.info
            } finally { Files.deleteIfExists(temp.toPath()) }
        }

    suspend fun export(context: Context, id: String, uri: Uri, progress: (Progress) -> Unit) =
        exclusive(context) { app, check ->
            val f = file(app, id)
            val m = parse(f, id)
            verify(f, m, check, progress)
            val length = HEADER + m.info.archiveBytes
            val writtenHash = sha()
            documentStream("export") { app.contentResolver.openOutputStream(uri, "wt") }.use { output ->
                Files.newInputStream(f.toPath(), NOFOLLOW_LINKS).use { input ->
                    require(copy(input, output, length, check, { progress(Progress("EXPORTING", it, length)) }, writtenHash) == length)
                }
                output.flush()
            }
            // Providers need not provide atomic rename or fsync. Compare readback
            // with the bytes actually written, without rereading the source archive.
            val remoteHash = sha()
            documentStream("export readback") { app.contentResolver.openInputStream(uri) }.use {
                val n = copy(it, null, length, check, { progress(Progress("VERIFYING_EXPORT", it, length)) }, remoteHash)
                require(n == length && MessageDigest.isEqual(writtenHash.digest(), remoteHash.digest())) {
                    "Export verification failed; provider may have left an incomplete document"
                }
            }
        }

    suspend fun delete(context: Context, id: String) = exclusive(context) { app, check ->
        check()
        Files.delete(file(app, id).toPath())
    }

    /** expectedIdentity includes null for a confirmed absent target. Never
     * restore into a different distribution or overwrite a changed target. */
    suspend fun restore(context: Context, id: String, distro: LinuxTerminalRuntime,
        expectedIdentity: String?, progress: (Progress) -> Unit) = exclusive(context) { app, check ->
        val f = file(app, id)
        val m = parse(f, id)
        require(m.info.distro == distro) { "Backup belongs to a different distribution" }
        verify(f, m, check, progress)
        val required = m.info.bytes + HEADROOM + m.info.entries * 4096L
        require(app.filesDir.usableSpace >= required) { "Insufficient storage to stage restored environment" }
        LinuxEnvironmentManager.restoreBackup(app, distro, expectedIdentity, m.info.image, prepare = { stage ->
            val root = Files.createDirectory(stage.resolve("rootfs"))
            payload(f).use { input ->
                LinuxBackupTar.extract(input, root, LinuxBackupTar.Count(m.info.entries, m.info.bytes), check) {
                    progress(Progress("RESTORING", it, m.info.bytes))
                }
            }
            // Reconstruct virtual mount points, not the previous host devices.
            for (name in listOf("proc", "sys")) Files.createDirectory(root.resolve(name))
            LinuxSystemBindings.prepareGuestDevices(root.toFile())
            LinuxGuestDnsFiles.restoreMetadata(root.toFile(), m.dns)
            Os.chmod(root.toString(), m.rootMode)
            Files.setLastModifiedTime(root, java.nio.file.attribute.FileTime.fromMillis(m.rootTime))
        }, onCommit = { progress(Progress("COMMITTING", cancellable = false)) })
    }
}
