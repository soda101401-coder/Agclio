package com.agclio.data.local

import android.system.Os
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.tar.TarUtils

/** Guest-only tar policy. Reuses the OCI path admission rule, but unlike
 * provisioning, a backup must preserve real hardlink topology or fail. */
internal object LinuxBackupTar {
    const val MAX_BYTES = 8L * 1024 * 1024 * 1024
    const val MAX_ENTRIES = 250_000
    private const val MAX_PATH = 4096
    data class Count(val entries: Int, val bytes: Long)

    // Reserved application-managed mount/projection locations, not arbitrary
    // user-installed binaries under HOME or /usr. /dev,/proc,/sys are virtual.
    val excluded = listOf("dev", "proc", "sys", "opt/agclio/cli", "opt/agclio/tools",
        "opt/agclio/components", "opt/agclio/sdk-components",
        "opt/agclio/kernel-cli", "opt/agclio/kernel-tools", "opt/agclio/managed-hub",
        "opt/agclio/bridge", "opt/agclio/projects", "opt/agclio/agent-data", "opt/agclio/agent-cache",
        "root/.agclio/agy-hub-preview", "run/agclio-bridge")
    private fun excluded(name: String) = excluded.any {
        name == it || (name.length > it.length && name[it.length] == '/' && name.startsWith(it))
    }
    private fun link2symlink(parts: List<String>) = parts.any {
        it == ".l2s" || it.startsWith(".l2s.") || it == ".agclio-l2s" || it.startsWith(".agclio-l2s.") || it.startsWith(".proot.l2s.")
    }

    internal fun name(raw: String): String {
        require(raw.toByteArray(Charsets.UTF_8).size in 1..MAX_PATH)
        val n = LinuxEnvironmentManager.archivePath(raw)
        val parts = n.split('/')
        require(n.isNotEmpty() && parts.size <= 128 &&
            parts.all { it.toByteArray(Charsets.UTF_8).size in 1..255 } && !link2symlink(parts)) {
            "Unsupported guest archive path or link2symlink metadata"
        }
        require(n == raw.trimEnd('/')) { "Noncanonical backup entry" }
        require(!excluded(n)) { "Reserved generated or virtual path in archive: $n" }
        return n
    }

    private fun target(value: String): String {
        require(value.toByteArray(Charsets.UTF_8).size in 1..MAX_PATH &&
            !value.contains('\u0000') && !link2symlink(value.split('/'))) { "Unsafe or nonportable guest link" }
        // Absolute targets are guest paths. Never resolve them against Android.
        return value
    }

    /** Same-device bind mounts do not change st_dev. Check the app's real
     * mount namespace as well; PRoot's virtual mounts do not exist here. */
    private fun rejectMountedTree(root: Path) {
        val prefix = root.toString()
        java.io.File("/proc/self/mountinfo").useLines { lines ->
            lines.forEach { line ->
                val fields = line.split(' ')
                require(fields.size >= 6) { "Cannot inspect mount namespace" }
                val mount = Regex("\\\\([0-7]{3})").replace(fields[4]) {
                    it.groupValues[1].toInt(8).toChar().toString()
                }
                if (mount == prefix || mount.startsWith("$prefix/")) {
                    require(mount != prefix && excluded(mount.removePrefix("$prefix/"))) {
                        "Mounted filesystem inside guest; backup refused"
                    }
                }
            }
        }
    }

    private data class Inode(val device: Long, val inode: Long)
    private data class Group(val first: String, val expected: Long, var seen: Long = 1)
    private data class Dir(val path: Path, val mode: Int, val time: Long)

    fun write(root: Path, output: OutputStream, check: () -> Unit, progress: (Long) -> Unit): Count {
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toFile().canonicalFile == root.toFile().absoluteFile)
        rejectMountedTree(root)
        val device = Os.lstat(root.toString()).st_dev
        val groups = mutableMapOf<Inode, Group>()
        val directoryStats = mutableMapOf<Path, android.system.StructStat>()
        var entries = 0
        var bytes = 0L
        val buffer = ByteArray(64 * 1024)
        fun add() { check(); require(++entries <= MAX_ENTRIES) { "Too many guest entries" } }
        TarArchiveOutputStream(GZIPOutputStream(output.buffered(), 64 * 1024), "UTF-8").use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            tar.setAddPaxHeadersForNonAsciiNames(true)
            fun put(path: Path, n: String, flag: Byte, size: Long = 0, link: String? = null) {
                val stat = Os.lstat(path.toString())
                require(stat.st_dev == device) { "Mounted filesystem inside guest; backup refused" }
                val e = TarArchiveEntry(n, flag)
                e.size = size
                // Android cannot restore guest UID/GID/setuid/setgid faithfully.
                e.mode = stat.st_mode and 1023
                e.setModTime(stat.st_mtime * 1000L)
                e.setUserId(0)
                e.setGroupId(0)
                if (link != null) e.linkName = link
                tar.putArchiveEntry(e)
            }
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check()
                    if (dir == root) {
                        directoryStats[dir] = Os.lstat(dir.toString())
                        return FileVisitResult.CONTINUE
                    }
                    val n = root.relativize(dir).toString()
                    if (excluded(n)) return FileVisitResult.SKIP_SUBTREE
                    // Empty legacy backing is not data; nonempty is rejected by caller.
                    if (n == ".l2s" || n == ".agclio-l2s") return FileVisitResult.SKIP_SUBTREE
                    name(n); add()
                    directoryStats[dir] = Os.lstat(dir.toString())
                    put(dir, "$n/", TarConstants.LF_DIR)
                    tar.closeArchiveEntry()
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    check()
                    val before = directoryStats.remove(dir) ?: error("Untracked guest directory")
                    val after = Os.lstat(dir.toString())
                    require(before.st_dev == after.st_dev && before.st_ino == after.st_ino &&
                        before.st_mtime == after.st_mtime) { "Guest directory changed during backup" }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check()
                    val n = root.relativize(file).toString()
                    if (excluded(n)) return FileVisitResult.CONTINUE
                    name(n)
                    val stat = Os.lstat(file.toString())
                    require(stat.st_dev == device) { "Mounted file inside guest; backup refused" }
                    if (attrs.isSymbolicLink) {
                        add()
                        require(stat.st_nlink == 1L) { "Hardlinked symbolic link is not supported" }
                        put(file, n, TarConstants.LF_SYMLINK, link = target(Files.readSymbolicLink(file).toString()))
                    } else if (attrs.isRegularFile) {
                        add()
                        val key = Inode(stat.st_dev, stat.st_ino)
                        val group = groups[key]
                        if (group != null) {
                            require(stat.st_nlink == group.expected)
                            group.seen++
                            put(file, n, TarConstants.LF_LINK, link = group.first)
                        } else {
                            if (stat.st_nlink > 1) groups[key] = Group(n, stat.st_nlink)
                            val size = stat.st_size
                            require(size >= 0 && size <= MAX_BYTES - bytes) { "Guest exceeds backup capacity" }
                            put(file, n, TarConstants.LF_NORMAL, size)
                            Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                                var remaining = size
                                while (remaining > 0) {
                                    check()
                                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                    require(count > 0) { "Guest file changed during backup" }
                                    tar.write(buffer, 0, count)
                                    remaining -= count
                                    bytes += count
                                    progress(bytes)
                                }
                                require(input.read() == -1) { "Guest file grew during backup" }
                            }
                            val after = Os.lstat(file.toString())
                            require(after.st_dev == stat.st_dev && after.st_ino == stat.st_ino &&
                                after.st_size == size && after.st_mtime == stat.st_mtime && after.st_nlink == stat.st_nlink) {
                                "Guest file changed during backup"
                            }
                        }
                    } else {
                        // Runtime IPC is intentionally excluded; unknown special
                        // devices are refused rather than silently lost.
                        val type = stat.st_mode and 61440
                        if (type == 4096 || type == 49152) return FileVisitResult.CONTINUE
                        error("Unsupported guest special file: $n")
                    }
                    tar.closeArchiveEntry()
                    return FileVisitResult.CONTINUE
                }
            })
            require(groups.values.all { it.seen == it.expected }) {
                "Hardlink group crosses excluded paths or guest boundary"
            }
            tar.finish()
        }
        return Count(entries, bytes)
    }

    /** Commons Compress handles tar/PAX, but its recursive PAX/long-name
     * parser otherwise accepts unbounded metadata before returning an entry.
     * Native v1 writes one small local PAX header, never GNU sparse/global PAX. */
    private class NativeTarInput(private val source: java.io.BufferedInputStream, private val max: Int) :
        TarArchiveInputStream(source, 512, "UTF-8") {
        var endRecords = 0
            private set
        private var headers = 0
        private var pendingPax = false

        override fun readRecord(): ByteArray? {
            val h = super.readRecord() ?: error("Missing tar end records")
            if (h.all { it == 0.toByte() }) {
                require(!pendingPax)
                endRecords++
                require(endRecords <= 2)
                return h
            }
            require(endRecords == 0 && ++headers <= max * 2)
            require(TarUtils.verifyCheckSum(h)) { "Invalid tar header checksum" }
            val flag = h[156]
            require(flag in byteArrayOf(TarConstants.LF_OLDNORM, TarConstants.LF_NORMAL,
                TarConstants.LF_LINK, TarConstants.LF_SYMLINK, TarConstants.LF_DIR,
                TarConstants.LF_PAX_EXTENDED_HEADER_LC)) { "Unsupported native tar type" }
            val size = TarUtils.parseOctalOrBinary(h, 124, 12)
            require(size in 0..MAX_BYTES)
            if (flag == TarConstants.LF_PAX_EXTENDED_HEADER_LC) {
                require(!pendingPax && size in 1..16384) { "Oversized or chained PAX header" }
                pendingPax = true
                source.mark(16385)
                val data = source.readNBytes(size.toInt())
                source.reset()
                require(data.size == size.toInt())
                validatePax(data)
            } else pendingPax = false
            return h
        }
    }

    private fun validatePax(data: ByteArray) {
        var offset = 0
        val keys = mutableSetOf<String>()
        while (offset < data.size) {
            val space = (offset until data.size).firstOrNull { data[it] == 32.toByte() }
                ?: error("Invalid PAX record")
            require(space - offset in 1..5)
            val length = String(data, offset, space - offset, Charsets.US_ASCII).toInt()
            require(length > space - offset + 2 && length <= data.size - offset)
            val end = offset + length
            require(data[end - 1] == 10.toByte())
            val value = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data, space + 1, end - space - 2)).toString()
            val key = value.substringBefore('=')
            require('=' in value && keys.add(key))
            val field = value.substringAfter('=')
            when (key) {
                "path" -> name(field)
                "linkpath" -> target(field)
                "size" -> require(field.toLong() in 0..MAX_BYTES)
                "mtime" -> require(field.length <= 32 && field.matches(Regex("-?[0-9]+(\\.[0-9]+)?")))
                else -> error("Unsupported PAX metadata: $key")
            }
            offset = end
        }
    }

    /** Only a fresh private staging tree. Create regular files/directories
     * first, real hardlinks next, symlinks last. Never extract through a link. */
    fun inspect(input: InputStream, expected: Count, check: () -> Unit,
        progress: (Long) -> Unit): Count = process(input, null, expected, check, progress)

    fun extract(input: InputStream, root: Path, expected: Count, check: () -> Unit,
        progress: (Long) -> Unit): Count = process(input, root, expected, check, progress)

    private fun process(input: InputStream, root: Path?, expected: Count, check: () -> Unit,
        progress: (Long) -> Unit): Count {
        require(expected.entries in 1..MAX_ENTRIES && expected.bytes in 0..MAX_BYTES)
        if (root != null) require(Files.isDirectory(root, NOFOLLOW_LINKS) &&
            Files.newDirectoryStream(root).use { !it.iterator().hasNext() })
        val seen = mutableMapOf<String, Char>()
        val dirs = mutableListOf<Dir>()
        val links = mutableListOf<Triple<String, String, Boolean>>()
        var bytes = 0L
        val buffer = ByteArray(64 * 1024)
        // Bound inflated tar framing as well as logical regular-file bytes.
        val gzip = GZIPInputStream(input.buffered(), buffer.size)
        val bounded = object : java.io.FilterInputStream(gzip) {
            var remaining = MAX_BYTES + 2L * 1024 * 1024 * 1024
            private fun account(n: Int): Int {
                if (n > 0) { remaining -= n; require(remaining >= 0) { "Inflated archive exceeds capacity" } }
                return n
            }
            override fun read(): Int {
                val value = super.read()
                if (value >= 0) account(1)
                return value
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int = account(super.read(b, off, len))
            override fun skip(n: Long): Long {
                val result = super.skip(minOf(n, remaining + 1))
                remaining -= result
                require(remaining >= 0)
                return result
            }
        }
        val source = bounded.buffered(32768)
        NativeTarInput(source, expected.entries).use { tar ->
            while (true) {
                check()
                val e = tar.nextTarEntry ?: break
                val n = name(e.name)
                require(n !in seen && seen.size < expected.entries)
                require(e.isCheckSumOK && !e.isSparse && tar.canReadEntryData(e)) { "Unsupported or corrupt tar entry" }
                require((e.linkFlag == TarConstants.LF_DIR) == e.name.endsWith('/')) { "Invalid tar directory type" }
                val path = root?.resolve(n)
                val parent = n.substringBeforeLast('/', "")
                require(parent.isEmpty() || seen[parent] == 'd') { "Missing or non-directory parent: $n" }
                if (path != null) require(!Files.exists(path, NOFOLLOW_LINKS))
                val time = e.modTime.time
                val mode = e.mode and 1023
                when {
                    e.linkFlag == TarConstants.LF_DIR -> {
                        require(e.size == 0L)
                        if (path != null) {
                            Files.createDirectory(path)
                            dirs.add(Dir(path, mode, time))
                        }
                        seen[n] = 'd'
                    }
                    e.isSymbolicLink || e.isLink -> {
                        require(e.size == 0L)
                        val hard = e.isLink
                        val dest = if (hard) name(e.linkName) else target(e.linkName)
                        if (hard) require(seen[dest] == 'f') { "Hardlink must refer to a prior regular file" }
                        seen[n] = if (hard) 'h' else 's'
                        if (root != null) links.add(Triple(n, dest, hard))
                    }
                    e.linkFlag == TarConstants.LF_NORMAL || e.linkFlag == TarConstants.LF_OLDNORM -> {
                        require(e.size in 0..(expected.bytes - bytes))
                        seen[n] = 'f'
                        if (path != null) Files.createFile(path)
                        path?.let { java.io.RandomAccessFile(it.toFile(), "rw") }.use { out ->
                            var remaining = e.size
                            while (remaining > 0) {
                                check()
                                val count = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                require(count > 0) { "Truncated tar file" }
                                // Dense tar representation preserves logical bytes. Recreate
                                // zero extents as holes where the destination FS supports it.
                                if (out != null) {
                                    if ((0 until count).all { buffer[it] == 0.toByte() })
                                        out.seek(out.filePointer + count)
                                    else out.write(buffer, 0, count)
                                }
                                remaining -= count
                                bytes += count
                                progress(bytes)
                            }
                            out?.setLength(e.size)
                            out?.fd?.sync()
                        }
                        if (path != null) {
                            Os.chmod(path.toString(), mode)
                            Files.setLastModifiedTime(path, FileTime.fromMillis(time))
                        }
                    }
                    else -> error("Unsupported tar file type")
                }
            }
            // Two zero records are required. Drain the same buffered source
            // to check the gzip trailer and reject nonzero trailing content.
            require(tar.endRecords == 2) { "Missing tar end records" }
            var padding = 0L
            while (true) {
                check()
                val n = source.read(buffer)
                if (n < 0) break
                padding += n
                require(padding <= 65536 && (0 until n).all { buffer[it] == 0.toByte() }) {
                    "Unexpected trailing tar data"
                }
            }
        }
        require(seen.size == expected.entries && bytes == expected.bytes) { "Archive inventory mismatch" }
        if (root == null) return Count(seen.size, bytes)
        links.filter { it.third }.forEach { (n, dest, _) ->
            check()
            val source = root.resolve(dest)
            require(Files.isRegularFile(source, NOFOLLOW_LINKS))
            Files.createLink(root.resolve(n), source) // never silently copy
        }
        links.filterNot { it.third }.forEach { (n, dest, _) ->
            check()
            Files.createSymbolicLink(root.resolve(n), java.nio.file.Paths.get(dest))
        }
        dirs.asReversed().forEach { dir ->
            Os.chmod(dir.path.toString(), dir.mode)
            Files.setLastModifiedTime(dir.path, FileTime.fromMillis(dir.time))
        }
        return Count(seen.size, bytes)
    }
}
