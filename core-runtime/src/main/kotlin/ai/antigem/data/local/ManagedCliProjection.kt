package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Only consumers that cannot use a read-only release get a private working
 * executable. The source is always an app-owned version, never another guest.
 * AGY Hub patches its executable in place; OpenCode ACP needs kernel exec.
 */
internal object ManagedCliProjection {
    private val lock = Any()
    private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")

    fun prepare(context: Context, distro: LinuxTerminalRuntime, mount: SharedTools.Mount,
                purpose: String, agent: String): String = synchronized(lock) {
        require((purpose == "managed-hub" && agent == "agy") ||
            (purpose == "kernel-cli" && agent == "opencode"))
        val release = File(mount.source)
        require(segment.matches(release.name))
        val source = File(release, agent)
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val relative = "opt/agclio/$purpose/$agent/${release.name}/$agent"
        val target = File(root, relative)
        materialize(root, source, target, fresh = agent == "agy")
        "/$relative"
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
        if (!fresh && Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) &&
            target.canExecute() && target.length() == source.length() &&
            target.lastModified() == source.lastModified()) return

        // Atomic independent copy, never a hard link or writable bind to the source.
        val temp = Files.createTempFile(parent.toPath(), ".cli-", ".tmp").toFile()
        try {
            Files.copy(source.toPath(), temp.toPath(), REPLACE_EXISTING)
            if (temp.length() != source.length() || !temp.setExecutable(true, true) ||
                !temp.setLastModified(source.lastModified())) {
                throw IOException("Cannot prepare CLI projection")
            }
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }
}
