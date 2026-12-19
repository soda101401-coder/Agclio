package ai.antigem.data.local

import android.system.Os
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE

/** Independent provenance retained after the install journal is removed.
 * Bind the recorded digest to the actual environment and rootfs directories.
 * This is app-owned metadata, not a proof against malicious same-UID changes. */
internal object LinuxInstalledImageReceipt {
    const val SOURCE_LOCAL_ARCHIVE = "local-archive-unverified"

    private fun identity(path: Path): String {
        require(Files.isDirectory(path, NOFOLLOW_LINKS) &&
            path.toFile().canonicalFile == path.toFile().absoluteFile)
        val stat = Os.lstat(path.toString())
        return "${stat.st_dev}:${stat.st_ino}"
    }

    private fun path(env: Path) = env.resolve("image-provenance")
    fun present(env: Path): Boolean = !Files.notExists(path(env), NOFOLLOW_LINKS)

    fun read(env: Path, distro: LinuxTerminalRuntime): String = record(env, distro)[1]

    fun source(env: Path, distro: LinuxTerminalRuntime): String =
        record(env, distro).let { if (it.size == 5) it[4] else "local-marker" }

    private fun record(env: Path, distro: LinuxTerminalRuntime): List<String> {
        val record = path(env)
        require(Files.isRegularFile(record, NOFOLLOW_LINKS) && Files.size(record) in 1..1024) {
            "Invalid image provenance"
        }
        val lines = Files.newInputStream(record, NOFOLLOW_LINKS).use {
            it.readNBytes(1025).decodeToString().trimEnd('\n').split('\n')
        }
        require((lines.size == 4 && lines[0] == "v1" ||
            lines.size == 5 && lines[0] == "v2" &&
                validSourceMetadata(lines[4])) &&
            LinuxSystemBindings.validInstalledImage(lines[1], distro.image) &&
            lines[2] == identity(env) && lines[3] == identity(env.resolve("rootfs"))) {
            "Image provenance does not match this environment"
        }
        return lines
    }

    /** Provenance is descriptive text, not an authorization list. Keep the on-disk record bounded. */
    internal fun validSourceMetadata(source: String): Boolean =
        source.isNotBlank() && source.toByteArray(Charsets.UTF_8).size <= 256 &&
            source.none { it.isISOControl() }

    fun create(env: Path, distro: LinuxTerminalRuntime, image: String, fromBackup: Boolean = false,
        archiveSource: String? = null, localArchive: Boolean = false) {
        require(LinuxSystemBindings.validInstalledImage(image, distro.image))
        require(listOf(fromBackup, archiveSource != null, localArchive).count { it } <= 1)
        val recordSource = when {
            fromBackup -> "backup-unverified"
            localArchive -> SOURCE_LOCAL_ARCHIVE
            else -> archiveSource?.let { "https-archive:" + it }
        }
        require(recordSource == null || validSourceMetadata(recordSource))
        val version = if (recordSource != null) "v2" else "v1"
        val source = if (recordSource != null) recordSource + "\n" else ""
        val bytes = "$version\n$image\n${identity(env)}\n${identity(env.resolve("rootfs"))}\n$source".toByteArray()
        writeNew(path(env), bytes)
    }

    fun writeMarker(env: Path, image: String) =
        writeNew(env.resolve("image"), (image + "\n").toByteArray())

    private fun writeNew(path: Path, bytes: ByteArray) {
        // Publish a complete record rather than leaving a truncated marker after interruption.
        require(Files.notExists(path, NOFOLLOW_LINKS))
        val temp = Files.createTempFile(path.parent, ".image-record-", ".tmp")
        try {
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(bytes)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            // Caller holds the exclusive environment lease; never replace a user file.
            require(Files.notExists(path, NOFOLLOW_LINKS))
            Files.move(temp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temp) }
    }
}
