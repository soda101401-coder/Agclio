package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.ArrayDeque

/** Resolve absolute symlinks within the guest, never the Android host. */
internal object LinuxRootfsIdentity {
    fun resolve(root: File, guest: String): File? = runCatching {
        if (!guest.startsWith("/") || '\u0000' in guest ||
            !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return@runCatching null
        val base = root.canonicalFile.toPath()
        val pending = ArrayDeque(guest.split('/'))
        var current = base
        var links = 0
        var steps = 0
        while (pending.isNotEmpty()) {
            if (++steps > 1024) return@runCatching null
            when (val part = pending.removeFirst()) {
                "", "." -> Unit
                ".." -> if (current != base) current = current.parent
                else -> {
                    val candidate = current.resolve(part)
                    if (Files.isSymbolicLink(candidate)) {
                        if (++links > 40) return@runCatching null
                        val target = Files.readSymbolicLink(candidate)
                        if (target.isAbsolute) current = base
                        target.toString().split('/').asReversed().forEach(pending::addFirst)
                    } else {
                        if (!Files.exists(candidate, NOFOLLOW_LINKS)) return@runCatching null
                        current = candidate
                        if (pending.isNotEmpty() && !Files.isDirectory(current, NOFOLLOW_LINKS))
                            return@runCatching null
                    }
                }
            }
        }
        current.toFile().takeIf { it.canonicalFile.toPath() == current && current.startsWith(base) }
    }.getOrNull()

    private val guestPaths = listOf("/etc/os-release", "/etc/passwd", "/usr/bin/env", "/bin/sh",
        "/lib/ld-linux-aarch64.so.1", "/lib64/ld-linux-aarch64.so.1", "/lib/ld-musl-aarch64.so.1",
        "/lib/aarch64-linux-gnu/libc.so.6", "/lib64/libc.so.6", "/usr/lib/libc.so.6")

    fun keyFiles(root: File): List<File> {
        val entries = guestPaths.mapNotNull { resolve(root, it) }
        val loaders = listOf("/bin/sh", "/usr/bin/env").mapNotNull { path ->
            resolve(root, path)?.let { runCatching { RuntimeElf.read(it)?.interpreter }.getOrNull() }
                ?.let { resolve(root, it) }
        }
        return (listOf(root, File(root.parentFile, "image")) + entries + loaders).distinct()
    }

    /** Check actual entrypoint and interpreter. Static guest binaries are
     * allowed; no host execute-access check on potentially noexec storage. */
    fun incompatibility(root: File, libc: RuntimeLibc): String? {
        for (path in listOf("/bin/sh", "/usr/bin/env")) {
            val file = resolve(root, path)?.takeIf { it.isFile && it.canRead() }
                ?: return "Missing guest entrypoint: " + path
            val elf = runCatching { RuntimeElf.read(file) }.getOrNull()
                ?: return "Invalid guest ELF: " + path
            if (elf.abi != "arm64-v8a") return "Guest ABI mismatch: " + path + " (" + elf.abi + ")"
            val interpreter = elf.interpreter ?: continue
            if (elf.libc != libc) return "Guest libc mismatch: " + path + " (" + elf.libc + ")"
            val loader = resolve(root, interpreter)?.takeIf { it.isFile && it.canRead() }
                ?: return "Missing guest loader: " + interpreter
            val loaderElf = runCatching { RuntimeElf.read(loader) }.getOrNull()
            if (loaderElf == null || loaderElf.abi != elf.abi || loaderElf.interpreter != null)
                return "Invalid guest loader: " + interpreter
        }
        return null
    }
}
