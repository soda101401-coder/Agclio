package com.agclio.data.local

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Shared crash-safe atomic file persistence helpers.
 * Writes to a sibling temporary file, optionally fsyncs data and parent directory,
 * atomically replaces the target, and always cleans up the temporary file on failure.
 */
object AtomicFiles {
    fun writeBytesAtomic(
        target: Path,
        bytes: ByteArray,
        tempPrefix: String = ".${target.fileName}-",
        tempSuffix: String = ".tmp",
        fsyncFile: Boolean = true,
        fsyncDir: Boolean = false,
        ownerOnly: Boolean = false,
    ) {
        val parent = requireNotNull(target.parent) { "Atomic write target has no parent: $target" }
        Files.createDirectories(parent)
        val temp = Files.createTempFile(parent, tempPrefix, tempSuffix)
        try {
            if (ownerOnly) {
                val f = temp.toFile()
                check(f.setReadable(false, false) && f.setWritable(false, false) &&
                    f.setReadable(true, true) && f.setWritable(true, true))
            }
            if (fsyncFile) {
                FileOutputStream(temp.toFile()).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
            } else {
                Files.write(temp, bytes)
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (fsyncDir) {
                syncDirectory(parent)
            }
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    fun writeBytesAtomic(
        target: File,
        bytes: ByteArray,
        tempPrefix: String = ".${target.name}-",
        tempSuffix: String = ".tmp",
        fsyncFile: Boolean = true,
        fsyncDir: Boolean = false,
        ownerOnly: Boolean = false,
    ) = writeBytesAtomic(
        target = target.toPath(),
        bytes = bytes,
        tempPrefix = tempPrefix,
        tempSuffix = tempSuffix,
        fsyncFile = fsyncFile,
        fsyncDir = fsyncDir,
        ownerOnly = ownerOnly,
    )

    fun writeTextAtomic(
        target: Path,
        text: String,
        charset: Charset = Charsets.UTF_8,
        tempPrefix: String = ".${target.fileName}-",
        tempSuffix: String = ".tmp",
        fsyncFile: Boolean = true,
        fsyncDir: Boolean = false,
    ) = writeBytesAtomic(
        target = target,
        bytes = text.toByteArray(charset),
        tempPrefix = tempPrefix,
        tempSuffix = tempSuffix,
        fsyncFile = fsyncFile,
        fsyncDir = fsyncDir,
    )

    fun writeTextAtomic(
        target: File,
        text: String,
        charset: Charset = Charsets.UTF_8,
        tempPrefix: String = ".${target.name}-",
        tempSuffix: String = ".tmp",
        fsyncFile: Boolean = true,
        fsyncDir: Boolean = false,
    ) = writeTextAtomic(
        target = target.toPath(),
        text = text,
        charset = charset,
        tempPrefix = tempPrefix,
        tempSuffix = tempSuffix,
        fsyncFile = fsyncFile,
        fsyncDir = fsyncDir,
    )

    fun syncDirectory(directory: Path) {
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    }
}
