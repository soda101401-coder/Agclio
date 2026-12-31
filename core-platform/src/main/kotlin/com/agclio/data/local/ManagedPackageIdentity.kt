package com.agclio.data.local

import com.agclio.domain.util.toHexString
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Stable content identity for locally exported portable tool packages. */
internal fun packageDigest(bundle: File): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    val base = bundle.toPath()
    fun field(value: String) {
        md.update(value.toByteArray(Charsets.UTF_8))
        md.update(0.toByte())
    }
    Files.walk(base).use { paths ->
        paths.sorted().forEach { file ->
            if (file == base || base.relativize(file).toString() == ".agclio-source-sha256") return@forEach
            field(base.relativize(file).toString())
            when {
                Files.isSymbolicLink(file) -> {
                    field("link")
                    field(Files.readSymbolicLink(file).toString())
                }
                Files.isDirectory(file, NOFOLLOW_LINKS) -> field("directory")
                Files.isRegularFile(file, NOFOLLOW_LINKS) -> {
                    field(if (Files.isExecutable(file)) "executable" else "file")
                    field(Files.size(file).toString())
                    Files.newInputStream(file).use { input ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val count = input.read(buf)
                            if (count < 0) break
                            md.update(buf, 0, count)
                        }
                    }
                }
                else -> error("Unsupported package entry: $file")
            }
        }
    }
    return md.digest().toHexString()
}

/** Equality is required at retirement time; old modified, private or unowned packages stay put. */
internal fun legacyDuplicatePackage(
    legacy: File,
    selected: File,
    store: File,
    tool: String,
    version: String,
    guestStoreRoot: String,
): Boolean = runCatching {
    val old = File(legacy, "package")
    val active = File(selected, "package")
    if (!Files.isDirectory(old.toPath(), NOFOLLOW_LINKS) || old.canonicalFile != old.absoluteFile ||
        !Files.isSymbolicLink(active.toPath()) || store.canonicalFile != store.absoluteFile ||
        !Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) return@runCatching false
    val prefix = "$guestStoreRoot/"
    val link = Files.readSymbolicLink(active.toPath()).toString()
    if (!link.startsWith(prefix)) return@runCatching false
    val parts = link.removePrefix(prefix).split('/')
    if (parts.size != 3 || parts[0] != tool || parts[2] != version ||
        parts.any { !it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}")) }) return@runCatching false
    val shared = File(store, parts.joinToString("/"))
    if (!Files.isDirectory(shared.toPath(), NOFOLLOW_LINKS) || shared.canonicalFile != shared.absoluteFile)
        return@runCatching false
    fun marker(dir: File): String? {
        val receipt = File(dir, ".agclio-source-sha256").toPath()
        return if (Files.isRegularFile(receipt, NOFOLLOW_LINKS) && Files.size(receipt) in 64L..65L)
            Files.readString(receipt).trim().takeIf { it.matches(Regex("[a-f0-9]{64}")) }
        else null
    }
    val oldMarker = marker(old) ?: return@runCatching false
    if (marker(shared) != oldMarker) return@runCatching false
    packageDigest(old) == packageDigest(shared)
}.getOrDefault(false)
