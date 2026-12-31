package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Reclaim only archives added to the managed runtime cache by this successful operation. */
internal class NativePackageCache private constructor(
    private val guest: File,
    private val store: File,
    private val family: String,
    private val before: Set<Path>?,
) {
    fun releaseDuplicates() {
        val existing = before ?: return
        // Cleanup is best-effort, never changes the original package manager result.
        runCatching {
            paths(guest, family).filterNot { it in existing }.forEach { relative ->
                runCatching archiveCheck@{
                    val archive = guest.toPath().resolve(relative)
                    val saved = store.toPath().resolve(relative)
                    if (!archive.isDirectFile() || !saved.isDirectFile()) return@archiveCheck
                    val original = attributes(archive)
                    val copy = attributes(saved)
                    if (original.size() <= 0L || original.size() != copy.size()) return@archiveCheck
                    if (!MessageDigest.isEqual(digest(archive), digest(saved))) return@archiveCheck
                    if (archive.isDirectFile() && saved.isDirectFile() &&
                        unchanged(original, attributes(archive)) && unchanged(copy, attributes(saved))) {
                        Files.deleteIfExists(archive)
                    }
                }
            }
        }
    }

    companion object {
        fun begin(guest: File, store: File, family: String) =
            NativePackageCache(guest, store, family, runCatching { paths(guest, family) }.getOrNull())

        private fun paths(directory: File, family: String): Set<Path> {
            val base = directory.toPath()
            if (Files.notExists(base, NOFOLLOW_LINKS)) return emptySet()
            check(Files.isDirectory(base, NOFOLLOW_LINKS) && directory.canonicalFile == directory.absoluteFile)
            return Files.walk(base, if (family == "dnf4" || family == "dnf5") 3 else 1).use { entries ->
                entries.map { base.relativize(it) }.filter { isPackage(it, family) }.iterator().asSequence().toSet()
            }
        }

        fun isPackage(relative: Path, family: String): Boolean {
            val name = relative.fileName.toString()
            return when (family) {
                "apt" -> relative.nameCount == 1 && name.endsWith(".deb")
                "apk" -> relative.nameCount == 1 && name.endsWith(".apk")
                "dnf4", "dnf5" -> relative.nameCount == 3 && relative.getName(1).toString() == "packages" &&
                    name.endsWith(".rpm")
                else -> false
            }
        }

        private fun Path.isDirectFile() =
            Files.isRegularFile(this, NOFOLLOW_LINKS) && toFile().canonicalFile == toFile().absoluteFile

        private fun attributes(path: Path) =
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

        private fun unchanged(before: BasicFileAttributes, after: BasicFileAttributes) =
            before.fileKey() != null && before.fileKey() == after.fileKey() &&
                before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()

        private fun digest(path: Path): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    md.update(buffer, 0, size)
                }
            }
            return md.digest()
        }
    }
}
