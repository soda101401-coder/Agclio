package ai.antigem.data.local

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Offline fallback for existing local installations. Managed component releases
 * remain the preferred read-only source on Crest. A guest-local copy is needed
 * for legacy installs and OpenCode's kernel-exec/PRoot path, which cannot safely
 * mount the app-owned component store read-only.
 *
 * Only known executable payloads are reused; never copy accounts, config,
 * workspaces, arbitrary npm trees or AGY's mutable security-patched executable.
 */
internal object SharedCliReuse {
    private const val TAG = "SharedCliReuse"
    private val lock = Any()
    private val names = listOf("claude", "opencode", "codex", "codex-acp")

    private fun present(file: File) = Files.exists(file.toPath(), NOFOLLOW_LINKS)

    /** Resolve only within the trusted root; reject redirected parent directories. */
    internal fun child(root: File, relative: String): File? = runCatching {
        val base = root.canonicalFile
        val result = File(base, relative)
        if (!result.toPath().normalize().startsWith(base.toPath()) ||
            result.canonicalFile != result.absoluteFile) null else result
    }.getOrNull()

    private fun source(root: File, relative: String): File? = runCatching {
        val base = root.canonicalFile
        val file = File(base, relative).canonicalFile
        file.takeIf { it.toPath().startsWith(base.toPath()) && it.isFile && it.canExecute() }
    }.getOrNull()

    internal fun compatible(file: File, libc: RuntimeLibc): Boolean = runCatching {
        val elf = RuntimeElf.read(file) ?: return@runCatching false
        file.isFile && file.canExecute() && elf.abi == "arm64-v8a" &&
            (elf.interpreter == null || elf.libc == libc)
    }.getOrDefault(false)

    private fun candidates(name: String): List<String> = buildList {
        add(".local/bin/$name")
        if (name == "opencode") add(".opencode/bin/opencode")
        if (name == "codex") add(".codex/packages/standalone/current/bin/codex")
        add(".bun/bin/$name")
        add(".npm-global/bin/$name")
    }

    private fun legacy(home: File, name: String, fromTermux: Boolean): File? {
        if (fromTermux && name !in listOf("claude", "opencode")) return null
        val direct = candidates(name).mapNotNull { source(home, it) }
        val claude = if (name == "claude") {
            child(home, ".local/share/claude/versions")?.listFiles()
                ?.filter { it.name.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")) }
                ?.sortedByDescending { it.lastModified() }
                ?.mapNotNull { source(home, ".local/share/claude/versions/" + it.name) }
                .orEmpty()
        } else emptyList()
        return (direct + claude).firstOrNull { compatible(it, RuntimeLibc.GLIBC) }
    }

    /** Publish a complete executable without replacing a guest-owned installation. */
    internal fun copyExecutable(file: File, dest: File, libc: RuntimeLibc): Boolean {
        if (present(dest) || !compatible(file, libc)) return false
        dest.parentFile!!.mkdirs()
        val tmp = Files.createTempFile(dest.parentFile!!.toPath(), ".agclio-cli-", ".tmp").toFile()
        try {
            file.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.setExecutable(true, true) || !compatible(tmp, libc)) return false
            // Same filesystem; link publication cannot replace an existing file or symlink.
            Files.createLink(dest.toPath(), tmp.toPath())
            return true
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    private fun installed(root: File, home: File, name: String): Boolean =
        candidates(name).any { present(File(home, it)) } ||
            listOf("usr/local/bin/$name", "usr/bin/$name", "bin/$name").any {
                present(File(root, it))
            }

    /** The official Codex package includes adjacent helper binaries and libraries. */
    private fun codexBundle(home: File, executable: File): File? = runCatching {
        val parent = child(home, ".codex/packages/standalone") ?: return@runCatching null
        val current = File(parent, "current").canonicalFile
        current.takeIf {
            it.isDirectory && it.toPath().startsWith(parent.toPath()) && it != parent &&
                File(it, "bin/codex").canonicalFile == executable
        }
    }.getOrNull()

    private fun removeStage(stage: Path) {
        Files.walkFileTree(stage, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun copyBundle(bundle: File, home: File, dest: File) {
        val target = child(home, ".local/share/agclio/cli/codex") ?: return
        if (present(target) || present(dest)) return
        target.parentFile!!.mkdirs()
        dest.parentFile!!.mkdirs()
        val stage = Files.createTempDirectory(target.parentFile!!.toPath(), ".codex-")
        val origin = bundle.toPath()
        try {
            Files.walkFileTree(origin, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.createDirectories(stage.resolve(origin.relativize(dir)))
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val output = stage.resolve(origin.relativize(file))
                    if (attrs.isSymbolicLink) {
                        val link = Files.readSymbolicLink(file)
                        require(!link.isAbsolute && file.parent.resolve(link).normalize().startsWith(origin) &&
                            file.toRealPath().startsWith(origin)) { "Codex bundle contains an external link" }
                        Files.createSymbolicLink(output, link)
                    } else {
                        require(attrs.isRegularFile) { "Unsupported Codex bundle entry" }
                        Files.copy(file, output)
                        if (Files.isExecutable(file)) check(output.toFile().setExecutable(true, true))
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            check(compatible(stage.resolve("bin/codex").toFile(), RuntimeLibc.GLIBC))
            Files.move(stage, target.toPath())
            Files.createSymbolicLink(dest.toPath(), dest.parentFile!!.toPath().relativize(File(target, "bin/codex").toPath()))
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) removeStage(stage)
        }
    }

    fun prepare(context: Context, distro: LinuxTerminalRuntime, kernelExec: Boolean = false) = synchronized(lock) {
        if (distro.libc != RuntimeLibc.GLIBC || !LinuxEnvironmentManager.installed(context, distro)) return@synchronized
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val home = child(root, "root") ?: return@synchronized
        val managed = SharedTools.binding(SharedTools.root(context), distro, LinuxExecPolicy.DEFAULT).mounts
        val homes = listOf(LocalEnvironmentManager.getHomeDir(context) to true) +
            LinuxTerminalRuntime.entries.filter {
                it != distro && it.libc == RuntimeLibc.GLIBC && LinuxEnvironmentManager.installed(context, it)
            }.mapNotNull {
                child(LinuxEnvironmentManager.rootfs(context, it), "root")?.let { home -> home to false }
            }
        for (name in if (kernelExec) listOf("opencode") else names) {
            try {
                if (installed(root, home, name)) continue
                val dest = child(home, ".local/bin/$name") ?: continue
                val mount = managed.firstOrNull { it.guest == "/opt/agclio/cli/$name" }
                if (mount != null) {
                    // Crest already binds the immutable managed release. PRoot gets a private copy.
                    if (kernelExec) copyExecutable(File(mount.source, name), dest, RuntimeLibc.GLIBC)
                    continue
                }
                for ((sourceHome, fromTermux) in homes) {
                    val file = legacy(sourceHome, name, fromTermux) ?: continue
                    if (name == "codex") {
                        val bundle = codexBundle(sourceHome, file)
                        if (bundle != null) {
                            copyBundle(bundle, home, dest)
                        } else {
                            // Never separate an executable from an unknown multi-file package.
                            if (file != File(sourceHome.canonicalFile, ".local/bin/codex")) continue
                            copyExecutable(file, dest, RuntimeLibc.GLIBC)
                        }
                    } else {
                        copyExecutable(file, dest, RuntimeLibc.GLIBC)
                    }
                    if (present(dest)) break
                }
            } catch (failure: Exception) {
                // Reuse is optional; a failed migration must not prevent the existing runtime from launching.
                Log.w(TAG, "Could not reuse $name in " + distro.container, failure)
            }
        }
    }
}
