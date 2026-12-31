package com.agclio.data.agent.acp

import com.agclio.domain.util.sha256Hex
import java.io.File
import java.nio.file.Files
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** The existing native registry is the publication receipt; the generation
 * name records the exact distribution and runtime that produced its command. */
internal object AcpInstallGeneration {
    private fun exactNpm(spec: String) =
        spec.substringAfterLast('@', "").matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?"))

    private fun exactUv(spec: String) =
        spec.substringAfter("==", "").matches(Regex("[0-9]+(?:\\.[A-Za-z0-9]+)*(?:[A-Za-z0-9.+-]*)")) && spec.contains("==")

    fun prefix(entry: AcpCatalogEntry, kind: String, binary: AcpBinaryDist?,
               runtimeId: String, runtimeType: String, abi: String, libc: String, bucket: String, environmentGeneration: String?): String? {
        if (entry.version.isBlank() || abi.isBlank() || environmentGeneration.isNullOrBlank()) return null
        val launch = { args:List<String>, env:Map<String,String> ->
            listOf(args.size.toString()) + args + listOf(env.size.toString()) +
                env.toSortedMap().flatMap { (k,v) -> listOf(k,v) }
        }
        val distribution = when (kind) {
            "binary" -> binary?.takeIf { !it.archiveUrl.isNullOrBlank() && it.sha256?.matches(Regex("[a-fA-F0-9]{64}")) == true }
                ?.let { listOf(it.platform, it.archiveUrl.orEmpty(), it.sha256.orEmpty().lowercase(), it.cmd) + launch(it.args,it.env) }
            "npx" -> entry.npx?.takeIf { exactNpm(it.packageSpec) }
                ?.let { listOf(it.runner,it.packageSpec) + launch(it.args,it.env) }
            "uvx" -> entry.uvx?.takeIf { exactUv(it.packageSpec) }
                ?.let { listOf(it.runner,it.packageSpec) + launch(it.args,it.env) }
            else -> null
        } ?: return null
        val source = listOf(entry.id, entry.version, kind, runtimeId, runtimeType, abi, libc, bucket, environmentGeneration) + distribution
        return safeVersion(entry.version) + "-" + sha256Hex(source.joinToString("") { "${it.length}:$it" }) + "-"
    }

    fun safeVersion(version: String) =
        version.ifBlank { "latest" }.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)

    fun name(prefix: String?, version: String) = (prefix ?: (safeVersion(version) + "-")) + UUID.randomUUID()

    /** No inference from legacy directories, floating sources, a PATH fallback,
     * or an unregistered directory that happens to have a matching version. */
    fun reusable(provider: AcpProvider?, version: String, target: String,
                 prefix: String?, args: List<String>, runtimeId: String, physicalRoot: (String) -> Path?, hostFile: (String) -> File?): Boolean {
        if (provider == null || prefix == null || provider.version != version ||
            provider.detectedRuntimeId != runtimeId || provider.command.drop(1) != args) return false
        val dir = provider.managedInstallDir ?: return false
        val name = dir.removePrefix("$target/")
        if (dir != "$target/$name" || '/' in name || !name.startsWith(prefix) ||
            runCatching { UUID.fromString(name.removePrefix(prefix)).toString() == name.removePrefix(prefix) }.getOrDefault(false).not()) return false
        val command = provider.command.firstOrNull() ?: return false
        if (!command.startsWith("$dir/")) return false
        val root = physicalRoot(dir) ?: return false
        val executable = hostFile(command) ?: return false
        return runCatching {
            Files.isDirectory(root, NOFOLLOW_LINKS) &&
                root.toRealPath() == root && hostFile(dir)?.canonicalFile?.toPath() == root &&
                executable.toPath().toRealPath().startsWith(root) &&
                executable.isFile && executable.canExecute()
        }.getOrDefault(false)
    }

    /** Reserve exactly one new app-owned physical generation, retaining its
     * file identity so failure cleanup cannot delete a replaced directory. */
    fun reserve(anchor: Path, relative: Path): Any {
        require(!relative.isAbsolute && relative.nameCount > 0 &&
            relative.none { it.toString().isBlank() || it.toString() in setOf(".", "..") })
        check(Files.isDirectory(anchor, NOFOLLOW_LINKS) && anchor.toRealPath() == anchor)
        var current = anchor
        for ((index, segment) in relative.withIndex()) {
            current = current.resolve(segment)
            if (index == relative.nameCount - 1) Files.createDirectory(current)
            else try { Files.createDirectory(current) } catch (_: FileAlreadyExistsException) { }
            check(Files.isDirectory(current, NOFOLLOW_LINKS) && current.toRealPath() == current) {
                "ACP installation directory redirected"
            }
        }
        return checkNotNull(Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey())
    }
}
