package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.io.IOException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.ArrayDeque

/** Resolve absolute symlinks within the guest, never the Android host. */
internal object LinuxRootfsIdentity {
    fun resolve(root: File, guest: String, componentsRoot: File? = null): File? =
        runCatching { resolveChecked(root, guest, componentsRoot) }.getOrNull()

    private fun resolveChecked(root: File, guest: String, componentsRoot: File? = null): File {
        require(guest.startsWith("/") && '\u0000' !in guest) { "Invalid absolute Guest path" }
        require(Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory) {
            "Guest root is not a direct directory"
        }
        val base = root.canonicalFile.toPath()
        val componentsBase = componentsRoot?.canonicalFile?.toPath()?.takeIf {
            Files.isDirectory(it, NOFOLLOW_LINKS)
        }
        val pending = ArrayDeque(guest.split('/'))
        var activeBase = base
        var current = base
        var links = 0
        var steps = 0
        while (pending.isNotEmpty()) {
            if (++steps > 1024) throw IOException("Guest path traversal limit: $guest")
            when (val part = pending.removeFirst()) {
                "", "." -> Unit
                ".." -> if (current != activeBase) current = current.parent
                else -> {
                    val candidate = current.resolve(part)
                    val attributes = Files.readAttributes(candidate, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (attributes.isSymbolicLink) {
                        if (++links > 40) throw IOException("Guest symlink traversal limit: $guest")
                        val target = Files.readSymbolicLink(candidate)
                        val targetStr = target.toString()
                        val storePrefix = "${SharedTools.STORE_GUEST_ROOT}/"
                        if (componentsBase != null && (targetStr == SharedTools.STORE_GUEST_ROOT || targetStr.startsWith(storePrefix))) {
                            activeBase = componentsBase
                            current = componentsBase
                            val rel = targetStr.removePrefix(SharedTools.STORE_GUEST_ROOT).trimStart('/')
                            if (rel.isNotEmpty()) rel.split('/').asReversed().forEach(pending::addFirst)
                            continue
                        }
                        if (target.isAbsolute) {
                            activeBase = base
                            current = base
                        }
                        val store = base.resolve(".l2s")
                        val crestBacking = target.isAbsolute && target.parent == store &&
                            target.fileName.toString().matches(Regex("\\.l2s\\.[0-9]+")) &&
                            LinuxSystemBindings.executorOwner(root) == LinuxExecutor.CREST.name &&
                            Files.isDirectory(store, NOFOLLOW_LINKS) &&
                            Files.isRegularFile(target, NOFOLLOW_LINKS)
                        val path = if (crestBacking) base.relativize(target) else target
                        path.toString().split('/').asReversed().forEach(pending::addFirst)
                    } else {
                        current = candidate
                        if (pending.isNotEmpty() && !attributes.isDirectory)
                            throw IOException("Guest path component is not a directory: $guest")
                    }
                }
            }
        }
        require(current.toFile().canonicalFile.toPath() == current && current.startsWith(activeBase)) {
            "Guest path identity mismatch: $guest"
        }
        return current.toFile()
    }

    private fun readable(root: File, path: String): File {
        val file = resolveChecked(root, path)
        require(file.isFile) { "Guest path is not a regular file: $path" }
        // Opening the file yields actual access errors rather than canRead=false.
        java.io.FileInputStream(file).use { }
        return file
    }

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
            val file = try { readable(root, path) }
                catch (failure: Exception) {
                    return LinuxCompatibility.failureDetail("Guest entrypoint unreachable: $path", failure)
                }
            val elf = try {
                RuntimeElf.read(file) ?: shebangInterpreter(file)?.let { target ->
                    RuntimeElf.read(readable(root, target))
                }
            } catch (failure: Exception) {
                return LinuxCompatibility.failureDetail("Guest entrypoint ELF: $path", failure)
            } ?: return "Invalid guest ELF: " + path
            if (elf.abi != "arm64-v8a") return "Guest ABI mismatch: " + path + " (" + elf.abi + ")"
            val interpreter = elf.interpreter ?: continue
            if (elf.libc != libc) return "Guest libc mismatch: " + path + " (" + elf.libc + ")"
            val loader = try { readable(root, interpreter) }
                catch (missing: java.nio.file.NoSuchFileException) {
                    return LinuxCompatibility.failureDetail("Missing guest loader: $interpreter", missing)
                } catch (failure: Exception) {
                    return LinuxCompatibility.failureDetail("Guest loader unreachable: $interpreter", failure)
                }
            val loaderElf = try { RuntimeElf.read(loader) }
                catch (failure: Exception) {
                    return LinuxCompatibility.failureDetail("Guest loader ELF: $interpreter", failure)
                }
            if (loaderElf == null || loaderElf.abi != elf.abi || loaderElf.interpreter != null)
                return "Invalid guest loader: " + interpreter
        }
        return null
    }

    /** Some minimal distros (e.g., Rocky Linux 10 coreutils-single) wrap /usr/bin/env in a #! script. */
    private fun shebangInterpreter(file: File): String? {
        val header = ByteArray(256)
        val count = file.inputStream().use { it.read(header) }
        if (count < 4 || header[0] != '#'.code.toByte() || header[1] != '!'.code.toByte()) return null
        val firstLine = header.decodeToString(2, count).lineSequence().firstOrNull()?.trim() ?: return null
        val interpreter = firstLine.substringBefore(' ').substringBefore('\t').trim()
        return interpreter.takeIf { it.startsWith("/") && it.length > 1 }
    }
}
