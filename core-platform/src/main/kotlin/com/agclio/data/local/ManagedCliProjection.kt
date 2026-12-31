package com.agclio.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/**
 * Only consumers that cannot use a read-only release get a private working
 * executable. The source is always an app-owned version, never another guest.
 * AGY Hub patches its executable in place; OpenCode ACP needs kernel exec.
 */
internal object ManagedCliProjection {
    private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")

    /** Multi-file release: publish a versioned link to the shared read-only
     * store; a guest's selected version is independent of repository active. */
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
}
