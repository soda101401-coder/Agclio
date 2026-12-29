package com.agclio.data.local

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

/**
 * Only consumers that cannot use a read-only release get a private working
 * executable. The source is always an app-owned version, never another guest.
 * AGY Hub patches its executable in place; OpenCode ACP needs kernel exec.
 */
internal object ManagedCliProjection {
    private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")

    /** Multi-file release: stage a guest-owned copy without following links or
     * exposing writable mounts of the shared component store. */
    fun prepareRelease(context: Context, distro: LinuxTerminalRuntime, mount: SharedTools.Mount,
                       id: String, entry: String): String = LinuxPreparationGate.withLock(context, distro) {
        val release = File(mount.source)
        require(segment.matches(id) && segment.matches(release.name))
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val relative = "opt/agclio/kernel-tools/$id/${release.name}"
        linkRelease(root, SharedTools.root(context), release, File(root, relative), entry)
        "/$relative"
    }

    /** Zero-copy projection: point the guest release at the shared read-only store mount and retire any legacy copy. */
    internal fun linkRelease(
        root: File,
        storeRoot: File,
        source: File,
        target: File,
        entry: String,
        sdkData: Boolean = false,
    ) {
        val base = root.canonicalFile.toPath()
        val storeCanon = storeRoot.canonicalFile
        val sourceCanon = source.canonicalFile
        val entryPath = File(entry).toPath()
        require(!entryPath.isAbsolute && entryPath == entryPath.normalize() && !entry.startsWith(".."))
        require(sourceCanon == source.absoluteFile &&
            Files.isDirectory(sourceCanon.toPath(), NOFOLLOW_LINKS) &&
            sourceCanon.toPath().startsWith(storeCanon.toPath()))
        val marker = ".agclio-source-sha256"
        val sourceMarker = File(sourceCanon, marker)
        require(Files.isRegularFile(sourceMarker.toPath(), NOFOLLOW_LINKS) &&
            sourceMarker.length() in 64L..65L && sourceMarker.readText().trim().matches(Regex("[a-f0-9]{64}")))
        val sourceEntry = File(sourceCanon, entry)
        require(sourceEntry.canonicalFile == sourceEntry.absoluteFile &&
            Files.isRegularFile(sourceEntry.toPath(), NOFOLLOW_LINKS) &&
            (if (sdkData) sourceEntry.length() > 0 else sourceEntry.canExecute()))
        val parent = checkNotNull(target.parentFile)
        Files.createDirectories(parent.toPath())
        val parentCanon = parent.canonicalFile
        require(parentCanon == parent.absoluteFile && parentCanon.toPath().startsWith(base))
        val targetPath = File(parentCanon, target.name).toPath()
        val relative = sourceCanon.relativeTo(storeCanon).invariantSeparatorsPath
        val guestTarget = java.nio.file.Paths.get("${SharedTools.STORE_GUEST_ROOT}/$relative")
        if (Files.isSymbolicLink(targetPath) && Files.readSymbolicLink(targetPath) == guestTarget) {
            return
        }
        val stage = Files.createTempFile(parentCanon.toPath(), ".link-", ".tmp")
        Files.delete(stage)
        var retired: Path? = null
        try {
            Files.createSymbolicLink(stage, guestTarget)
            if (Files.exists(targetPath, NOFOLLOW_LINKS)) {
                if (Files.isDirectory(targetPath, NOFOLLOW_LINKS)) {
                    val aside = Files.createTempDirectory(parentCanon.toPath(), ".retire-")
                    Files.delete(aside)
                    Files.move(targetPath, aside, ATOMIC_MOVE)
                    retired = aside
                } else {
                    Files.delete(targetPath)
                }
            }
            Files.move(stage, targetPath, ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            retired?.toFile()?.deleteRecursively()
            retired = null
        } finally {
            Files.deleteIfExists(stage)
            if (retired != null && Files.notExists(targetPath, NOFOLLOW_LINKS)) {
                runCatching { Files.move(retired, targetPath, ATOMIC_MOVE) }
            }
        }
    }

    /** Remove stale older versions (symlinks or legacy physical copies) in a guest tool directory. */
    internal fun pruneOtherReleases(toolDir: File, keepVersion: String) {
        if (!toolDir.isDirectory || Files.isSymbolicLink(toolDir.toPath())) return
        val dirCanon = toolDir.canonicalFile
        if (dirCanon != toolDir.absoluteFile) return
        dirCanon.listFiles().orEmpty().forEach { entry ->
            val name = entry.name
            if (name == keepVersion || name == "selected" || name.startsWith(".")) return@forEach
            val path = entry.toPath()
            if (Files.isSymbolicLink(path)) {
                Files.deleteIfExists(path)
            } else if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                entry.deleteRecursively()
            }
        }
    }

    internal fun materializeRelease(root: File, source: File, target: File, entry: String, sdkData: Boolean = false) {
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
            Files.isRegularFile(sourceEntry.toPath(), NOFOLLOW_LINKS) && (if (sdkData) sourceEntry.length() > 0 else sourceEntry.canExecute()))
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
                Files.isRegularFile(localEntry.toPath(), NOFOLLOW_LINKS) && (if (sdkData) localEntry.length() > 0 else localEntry.canExecute())) {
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
            require(stage.resolve(entryPath).toFile().let { if (sdkData) it.isFile && it.length() > 0 else it.canExecute() })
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
}
