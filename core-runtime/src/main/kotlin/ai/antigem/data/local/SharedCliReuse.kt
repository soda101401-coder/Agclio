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
    private val names = listOf("claude", "opencode", "codex", "codex-acp")

    private fun present(file: File) = Files.exists(file.toPath(), NOFOLLOW_LINKS)

    /** Resolve only within the trusted root; reject redirected parent directories. */
    internal fun child(root: File, relative: String): File? = runCatching {
        val base = root.canonicalFile
        val result = File(base, relative)
        if (!result.toPath().normalize().startsWith(base.toPath()) ||
            result.canonicalFile != result.absoluteFile) null else result
    }.getOrNull()

    /** Resolve guest absolute /root links as guest paths, not Android host paths. */
    internal fun resolveInHome(root: File, relative: String, guest: Boolean): File? = runCatching {
        val base = root.canonicalFile.toPath()
        var pending = base.resolve(relative).normalize()
        repeat(32) {
            if (!pending.startsWith(base)) return@runCatching null
            var cursor = base
            val parts = base.relativize(pending).toList()
            var redirected = false
            for ((index, part) in parts.withIndex()) {
                cursor = cursor.resolve(part)
                if (!Files.isSymbolicLink(cursor)) continue
                val link = Files.readSymbolicLink(cursor)
                val resolved = when {
                    !link.isAbsolute -> cursor.parent.resolve(link)
                    guest && link.startsWith(java.nio.file.Paths.get("/root")) ->
                        base.resolve(java.nio.file.Paths.get("/root").relativize(link))
                    !guest -> link.toFile().canonicalFile.toPath()
                    else -> return@runCatching null
                }
                pending = parts.drop(index + 1).fold(resolved) { p, next -> p.resolve(next) }.normalize()
                redirected = true
                break
            }
            if (!redirected) return@runCatching cursor.toFile()
        }
        null
    }.getOrNull()

    private fun source(root: File, relative: String, guest: Boolean): File? =
        resolveInHome(root, relative, guest)?.takeIf { it.isFile && it.canExecute() }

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
        if (fromTermux && name !in listOf("claude", "opencode", "codex")) return null
        val direct = candidates(name).mapNotNull { source(home, it, !fromTermux) }
        val claude = if (name == "claude") {
            child(home, ".local/share/claude/versions")?.listFiles()
                ?.filter { it.name.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")) }
                ?.sortedByDescending { it.lastModified() }
                ?.mapNotNull { source(home, ".local/share/claude/versions/" + it.name, !fromTermux) }
                .orEmpty()
        } else emptyList()
        return (direct + claude).firstOrNull { compatible(it, RuntimeLibc.GLIBC) }
    }

    private fun publish(context: Context, source: Path, target: Path): Boolean {
        val binary = RustProcessRuntime.executable(context)?.takeIf(File::canExecute)
            ?: throw java.io.IOException("Rust runtime core is unavailable")
        val process = ProcessBuilder(binary.absolutePath, "publish-noreplace-v1",
            source.toString(), target.toString()).redirectErrorStream(true)
            .apply { environment().clear() }.start()
        try {
            if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                throw java.io.IOException("CLI publication timed out")
            }
            return when (process.exitValue()) {
                0 -> true
                3 -> false
                else -> throw java.io.IOException(process.inputStream.readNBytes(1024).decodeToString())
            }
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }

    /** Publish a complete executable without replacing a guest-owned installation. */
    private fun copyExecutable(context: Context, file: File, dest: File, libc: RuntimeLibc): Boolean {
        if (present(dest) || !compatible(file, libc)) return false
        dest.parentFile!!.mkdirs()
        val tmp = Files.createTempFile(dest.parentFile!!.toPath(), ".agclio-cli-", ".tmp").toFile()
        try {
            file.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.setExecutable(true, true) || !compatible(tmp, libc)) return false
            return publish(context, tmp.toPath(), dest.toPath())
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
    private fun codexBundle(home: File, executable: File, guest: Boolean): File? = runCatching {
        val parent = child(home, ".codex/packages/standalone") ?: return@runCatching null
        val current = resolveInHome(home, ".codex/packages/standalone/current", guest) ?: return@runCatching null
        current.takeIf {
            it.isDirectory && it.toPath().startsWith(parent.toPath()) && it != parent &&
                resolveInHome(home, it.relativeTo(home.canonicalFile).invariantSeparatorsPath + "/bin/codex", guest) == executable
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

    private fun copyBundle(context: Context, bundle: File, sourceHome: File, home: File, dest: File, guest: Boolean) {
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
                        val relative = sourceHome.canonicalFile.toPath().relativize(file).toString()
                        val linked = resolveInHome(sourceHome, relative, guest)?.toPath()
                        require(linked != null && linked.startsWith(origin) && Files.exists(linked)) {
                            "Codex bundle contains an external or broken link"
                        }
                        Files.createSymbolicLink(output, output.parent.relativize(stage.resolve(origin.relativize(linked))))
                    } else {
                        require(attrs.isRegularFile) { "Unsupported Codex bundle entry" }
                        Files.copy(file, output)
                        if (Files.isExecutable(file)) check(output.toFile().setExecutable(true, true))
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            check(compatible(stage.resolve("bin/codex").toFile(), RuntimeLibc.GLIBC))
            if (!publish(context, stage, target.toPath())) return
            try {
                Files.createSymbolicLink(dest.toPath(), dest.parentFile!!.toPath().relativize(File(target, "bin/codex").toPath()))
            } catch (failure: Exception) {
                // Only the just-published bundle belongs to this attempt.
                removeStage(target.toPath())
                throw failure
            }
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) removeStage(stage)
        }
    }

    fun prepare(context: Context, distro: LinuxTerminalRuntime, kernelExec: Boolean = false, only: String? = null) =
        LinuxPreparationGate.withLock(context, distro) {
        if (distro.libc != RuntimeLibc.GLIBC || !LinuxEnvironmentManager.installed(context, distro)) return@withLock
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val home = child(root, "root") ?: return@withLock
        // Resolve other environments only after acquiring their own use lease.
        // Reuse is optional; an occupied or recovering source is skipped.
        val sources: List<LinuxTerminalRuntime?> = listOf(null) + LinuxTerminalRuntime.entries.filter {
            it != distro && it.libc == RuntimeLibc.GLIBC && LinuxEnvironmentManager.installed(context, it)
        }
        val selected = if (kernelExec) listOf("opencode") else names
        for (name in selected.filter { only == null || it == only }) {
            try {
                if (installed(root, home, name)) continue
                val dest = child(home, ".local/bin/$name") ?: continue
                val managed = if (name == "codex-acp") SharedTools.version(context, SharedTool.CODEX_ACP) != null
                else SharedTools.hasPortableCli(context, name)
                if (managed) continue
                for (source in sources) {
                    val sourceLease = runCatching {
                        if (source == null) LinuxEnvironmentLease.useTermux(context)
                        else LinuxEnvironmentLease.use(context, source)
                    }.getOrNull() ?: continue
                    try {
                        val sourceHome = if (source == null) LocalEnvironmentManager.getHomeDir(context)
                            else if (LinuxEnvironmentManager.installed(context, source))
                                child(LinuxEnvironmentManager.rootfs(context, source), "root") ?: continue
                            else continue
                        val file = legacy(sourceHome, name, source == null) ?: continue
                        if (name == "codex") {
                            val bundle = codexBundle(sourceHome, file, guest = source != null)
                            if (bundle != null) {
                                copyBundle(context, bundle, sourceHome, home, dest, guest = source != null)
                            } else {
                                // Never separate an executable from an unknown multi-file package.
                                if (file != File(sourceHome.canonicalFile, ".local/bin/codex") ||
                                    !LegacyCodexComponent.isStaticArm64(file)) continue
                                copyExecutable(context, file, dest, RuntimeLibc.GLIBC)
                            }
                        } else {
                            copyExecutable(context, file, dest, RuntimeLibc.GLIBC)
                        }
                        if (present(dest)) break
                    } finally { sourceLease.close() }
                }
            } catch (failure: Exception) {
                if (only == name) throw java.io.IOException("Failed to map the existing $name release into the guest", failure)
                // Reuse is optional; a failed migration must not prevent the existing runtime from launching.
                Log.w(TAG, "Could not reuse $name in " + distro.container, failure)
            }
        }
    }
}
