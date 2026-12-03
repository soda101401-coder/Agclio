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
        materializeRelease(root, release, File(root, relative), entry)
        "/$relative"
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
