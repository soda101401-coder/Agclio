package ai.antigem.data.local

import java.io.File
import java.nio.file.Files

internal object SharedCliReuse {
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
}
