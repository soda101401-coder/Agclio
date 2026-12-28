package ai.antigem.data.local

import ai.antigem.domain.util.toHexString
import android.content.Context
import android.net.Uri
import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

private const val MAX_LOCAL_ARCHIVE = 1024L * 1024 * 1024

internal suspend fun LinuxEnvironmentManager.provisionLocalArchive(
    context: Context, distro: LinuxTerminalRuntime, stage: Path, uri: Uri,
): String {
    require(Files.isDirectory(stage, NOFOLLOW_LINKS))
    val archive = stage.resolve(".local-import.bin").toFile()
    val root = Files.createDirectory(stage.resolve("rootfs"))
    try {
        val hash = copyUriWithSha256(context, uri, archive)
        val zip = archive.inputStream().use {
            it.readNBytes(4).contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
        }
        if (zip) extractLocalZip(archive, stage, root) else extractLocalTarOrOci(archive, root)
        unwrapSingleRootfsDirectory(root)
        for ((dir, mode) in listOf("root" to 448, "tmp" to 1023)) {
            val target = root.resolve(dir)
            if (Files.notExists(target, NOFOLLOW_LINKS)) {
                Files.createDirectory(target)
                Os.chmod(target.toString(), mode)
            }
        }
        verifyArchiveRelease(root, distro)
        rootfsProblem(root.toFile(), distro)?.let { throw IOException(it) }
        val image = LinuxImageSources.archiveImage(distro, hash)
        finishProvision(context, distro, stage, image, source = null, localArchive = true)
        return image
    } finally {
        Files.deleteIfExists(archive.toPath())
    }
}

private suspend fun copyUriWithSha256(context: Context, uri: Uri, target: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IOException("Cannot open selected archive file")
    val bytes = input.use {
        val bounded = boundedLocalArchive(it, MAX_LOCAL_ARCHIVE)
        Files.newOutputStream(target.toPath(), CREATE_NEW).buffered().use { out ->
            copyLocalArchiveEntry(bounded, out, ByteArray(64 * 1024), md)
        }
    }
    require(bytes > 0) { "Selected archive file is empty" }
    return "sha256:" + md.digest().toHexString()
}

/** Count every byte consumed by tar metadata, padding and skipped entries as well as payload. */
internal suspend fun boundedLocalArchive(
    input: InputStream, limit: Long = LinuxEnvironmentManager.MAX_EXPANDED,
): InputStream {
    val context = currentCoroutineContext()
    return object : InputStream() {
        private var remaining = limit
        private val byte = ByteArray(1)

        override fun read(): Int =
            if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            context.ensureActive()
            val count = input.read(buffer, offset, minOf(length.toLong(), remaining + 1).toInt())
            if (count > 0) {
                remaining -= count
                require(remaining >= 0) { "Local archive exceeds the permitted byte limit" }
            }
            return count
        }

        override fun close() = input.close()
    }
}

private suspend fun LinuxEnvironmentManager.extractLocalTarOrOci(archive: File, root: Path) {
    val oci = TarArchiveInputStream(boundedLocalArchive(openImageArchive(archive))).use { tar ->
        var hasIndex = false
        var hasBlob = false
        repeat(64) {
            val entry = tar.nextTarEntry ?: return@use false
            val name = archivePath(entry.name)
            if (name == "index.json") hasIndex = true
            if (name.startsWith("blobs/sha256/")) hasBlob = true
            if (hasIndex && hasBlob) return@use true
        }
        false
    }
    if (oci) extractOciArchive(archive, root, localArchive = true)
    else extract(archive, root, allowGuestDevices = true, localArchive = true)
}

private suspend fun LinuxEnvironmentManager.extractLocalZip(zipFile: File, stage: Path, root: Path) {
    var innerName: String? = null
    var innerCount = 0
    var files = 0
    readLocalZip(zipFile) scan@{ entry, name, _, _ ->
        if (entry.isDirectory || name.isEmpty() || name.startsWith("__MACOSX/")) return@scan
        files++
        if (name.lowercase().let { it.endsWith(".tar.gz") || it.endsWith(".tgz") ||
            it.endsWith(".tar.xz") || it.endsWith(".txz") || it.endsWith(".tar") }) {
            innerCount++
            innerName = name
        }
    }
    if (innerCount == 1 && files <= 6) {
        val inner = stage.resolve(".local-inner.tar")
        try {
            readLocalZip(zipFile) { entry, name, input, buffer ->
                if (!entry.isDirectory && name == innerName) {
                    val bounded = boundedLocalArchive(input, MAX_LOCAL_ARCHIVE)
                    Files.newOutputStream(inner, CREATE_NEW).buffered().use { out ->
                        require(copyLocalArchiveEntry(bounded, out, buffer) > 0) { "Empty inner Linux archive" }
                    }
                }
            }
            extractLocalTarOrOci(inner.toFile(), root)
        } finally {
            Files.deleteIfExists(inner)
        }
    } else {
        readLocalZip(zipFile) extract@{ entry, name, input, buffer ->
            if (name.isEmpty() || name.startsWith("__MACOSX/")) return@extract
            val path = root.resolve(name)
            require(path.startsWith(root))
            if (entry.isDirectory) {
                Files.createDirectories(path)
                Os.chmod(path.toString(), 493)
            } else {
                Files.createDirectories(path.parent)
                Files.newOutputStream(path, CREATE_NEW).buffered().use { out -> copyLocalArchiveEntry(input, out, buffer) }
                val executable = name.contains("/bin/") || name.contains("/sbin/") ||
                    name.startsWith("bin/") || name.startsWith("sbin/") || name.contains(".so")
                Os.chmod(path.toString(), if (executable) 493 else 420)
            }
        }
    }
}

/** Drain even ignored entries through the same shared budget before advancing ZipInputStream. */
private suspend fun LinuxEnvironmentManager.readLocalZip(
    file: File, visit: suspend (ZipEntry, String, InputStream, ByteArray) -> Unit,
) {
    ZipInputStream(file.inputStream().buffered()).use { zip ->
        val input = boundedLocalArchive(zip)
        val buffer = ByteArray(64 * 1024)
        var count = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = zip.nextEntry ?: break
            require(++count <= MAX_ENTRIES) { "Too many archive entries" }
            visit(entry, archivePath(entry.name), input, buffer)
            copyLocalArchiveEntry(input, null, buffer)
        }
    }
}

internal fun copyLocalArchiveEntry(input: InputStream, out: OutputStream?, buffer: ByteArray, digest: MessageDigest? = null): Long {
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return total
        require(count > 0) { "Archive read made no progress" }
        total += count
        digest?.update(buffer, 0, count)
        out?.write(buffer, 0, count)
    }
}

private fun unwrapSingleRootfsDirectory(root: Path) {
    if (Files.isDirectory(root.resolve("etc"), NOFOLLOW_LINKS)) return
    val single = Files.list(root).use { stream -> stream.limit(2).toList().singleOrNull() } ?: return
    if (!Files.isDirectory(single, NOFOLLOW_LINKS) || !Files.isDirectory(single.resolve("etc"), NOFOLLOW_LINKS)) return
    Files.list(single).use { stream ->
        stream.forEach { child -> Files.move(child, root.resolve(child.fileName)) }
    }
    Files.delete(single)
}
