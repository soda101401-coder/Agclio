package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Only consumers that cannot use a read-only release get a private working
 * executable. The source is always an app-owned version, never another guest.
 * AGY Hub patches its executable in place; OpenCode ACP needs kernel exec.
 */
internal object ManagedCliProjection {
    private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")

    fun prepare(context: Context, distro: LinuxTerminalRuntime, mount: SharedTools.Mount,
                purpose: String, agent: String): String = LinuxPreparationGate.withLock(context, distro) {
        require((purpose == "managed-hub" && agent == "agy") ||
            (purpose == "kernel-cli" && agent in setOf("opencode", "claude", "agy")))
        val release = File(mount.source)
        require(segment.matches(release.name))
        val source = File(release, agent)
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val relative = "opt/agclio/$purpose/$agent/${release.name}/$agent"
        val target = File(root, relative)
        // Rust PrivateHubImage stages its own patched copy in /root/.antigem/agy-hub-preview/agy-hub
        // without mutating this projection, so already-projected versions are safely reused.
        materialize(root, source, target, fresh = false)
        "/$relative"
    }

    /** Multi-file release: stage a guest-owned copy without following links or
     * exposing writable mounts of the shared component store. */
    fun prepareRelease(context: Context, distro: LinuxTerminalRuntime, mount: SharedTools.Mount,
                       id: String, entry: String): String = LinuxPreparationGate.withLock(context, distro) {
        val release = File(mount.source)
        require(segment.matches(id) && segment.matches(release.name))
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val relative = "opt/agclio/kernel-tools/$id/${release.name}"
        materializeRelease(root, release, File(root, relative), entry)
        "/$relative"
    }

    internal fun materializeRelease(root: File, source: File, target: File, entry: String) {
        val base = root.canonicalFile.toPath()
        val sourcePath = source.toPath()
        val targetPath = target.toPath()
        val entryPath = File(entry).toPath()
        require(!entryPath.isAbsolute && entryPath == entryPath.normalize() && !entry.startsWith(".."))
        require(targetPath.startsWith(base) && target.canonicalFile == target.absoluteFile &&
            source.canonicalFile == source.absoluteFile && Files.isDirectory(sourcePath, NOFOLLOW_LINKS))
        val marker = ".agclio-source-sha256"
        val sourceMarker = File(source, marker)
        require(Files.isRegularFile(sourceMarker.toPath(), NOFOLLOW_LINKS) &&
            sourceMarker.length() in 64L..65L && sourceMarker.readText().trim().matches(Regex("[a-f0-9]{64}")))
        val sourceEntry = File(source, entry)
        require(sourceEntry.canonicalFile == sourceEntry.absoluteFile &&
            Files.isRegularFile(sourceEntry.toPath(), NOFOLLOW_LINKS) && sourceEntry.canExecute())
        val parent = checkNotNull(target.parentFile)
        Files.createDirectories(parent.toPath())
        require(parent.canonicalFile == parent.absoluteFile)
        if (Files.exists(targetPath, NOFOLLOW_LINKS)) {
            val localMarker = File(target, marker)
            val localEntry = File(target, entry)
            require(Files.isDirectory(targetPath, NOFOLLOW_LINKS) &&
                Files.isRegularFile(localMarker.toPath(), NOFOLLOW_LINKS) &&
                localMarker.canonicalFile == localMarker.absoluteFile &&
                localMarker.length() == sourceMarker.length() &&
                localMarker.readText() == sourceMarker.readText() &&
                localEntry.canonicalFile == localEntry.absoluteFile &&
                Files.isRegularFile(localEntry.toPath(), NOFOLLOW_LINKS) && localEntry.canExecute()) {
                "Existing private release is incomplete or modified: $target"
            }
            return
        }
        val stage = Files.createTempDirectory(parent.toPath(), ".release-")
        try {
            Files.walkFileTree(sourcePath, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.createDirectories(stage.resolve(sourcePath.relativize(dir)))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val dest = stage.resolve(sourcePath.relativize(file))
                    if (attrs.isSymbolicLink) {
                        val link = Files.readSymbolicLink(file)
                        require(!link.isAbsolute &&
                            file.parent.resolve(link).normalize().startsWith(sourcePath) &&
                            file.toFile().canonicalFile.toPath().startsWith(sourcePath)) {
                            "Unsafe component symlink: $file"
                        }
                        Files.createSymbolicLink(dest, link)
                    } else {
                        require(attrs.isRegularFile) { "Unsupported component entry: $file" }
                        Files.copy(file, dest)
                        if (Files.isExecutable(file)) require(dest.toFile().setExecutable(true, true))
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            require(stage.resolve(entryPath).toFile().canExecute())
            Files.move(stage, targetPath, ATOMIC_MOVE)
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) Files.walkFileTree(stage, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    /** A private executable may have been modified without changing its size
     * or mtime. Compare bounded chunks instead of loading the entire CLI. */
    private fun samePayload(source: File, target: File): Boolean {
        source.inputStream().buffered().use { left ->
            target.inputStream().buffered().use { right ->
                val first = ByteArray(64 * 1024)
                val second = ByteArray(first.size)
                while (true) {
                    val count = left.readNBytes(first, 0, first.size)
                    val other = right.readNBytes(second, 0, second.size)
                    if (count != other) return false
                    if (count == 0) return true
                    for (i in 0 until count) if (first[i] != second[i]) return false
                }
            }
        }
    }

    internal fun materialize(root: File, source: File, target: File, fresh: Boolean) {
        val base = root.canonicalFile
        if (!target.absoluteFile.toPath().startsWith(base.toPath()) ||
            target.canonicalFile != target.absoluteFile ||
            source.canonicalFile != source.absoluteFile ||
            !Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) || !source.canExecute()) {
            throw IOException("Invalid managed CLI projection")
        }
        val parent = target.parentFile ?: throw IOException("Missing CLI projection directory")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create CLI projection directory")
        if (parent.canonicalFile != parent.absoluteFile) throw IOException("Redirected CLI projection directory")
        val sourceMarker = source.parentFile?.let { File(it, ".agclio-source-sha256") }?.takeIf {
            Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && it.length() in 64L..65L
        }
        val targetMarker = File(parent, ".agclio-source-sha256")
        if (!fresh && Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) &&
            target.canExecute() && target.length() == source.length() &&
            target.lastModified() == source.lastModified()) {
            val markerMatches = sourceMarker != null &&
                Files.isRegularFile(targetMarker.toPath(), NOFOLLOW_LINKS) &&
                targetMarker.length() == sourceMarker.length() &&
                targetMarker.readText() == sourceMarker.readText()
            if (markerMatches || samePayload(source, target)) {
                if (sourceMarker != null && !markerMatches) {
                    runCatching { Files.copy(sourceMarker.toPath(), targetMarker.toPath(), REPLACE_EXISTING) }
                }
                return
            }
        }

        // Atomic independent copy, never a hard link or writable bind to the source.
        val temp = Files.createTempFile(parent.toPath(), ".cli-", ".tmp").toFile()
        try {
            Files.copy(source.toPath(), temp.toPath(), REPLACE_EXISTING)
            if (temp.length() != source.length() || !temp.setExecutable(true, true) ||
                !temp.setLastModified(source.lastModified())) {
                throw IOException("Cannot prepare CLI projection")
            }
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            if (sourceMarker != null) {
                Files.copy(sourceMarker.toPath(), targetMarker.toPath(), REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }
}
