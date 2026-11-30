package ai.antigem.data.local

import java.io.File
import java.net.InetAddress
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

/** Guest resolver ownership is proven by an exact last-written receipt outside rootfs.
 * A modified or pre-existing file belongs to the guest; it must not be overwritten.
 * Callers serialize updates. This is data protection, not isolation from same-UID guests.
 */
internal object LinuxGuestDnsFiles {
    private const val MAX_BYTES = 4096
    private const val HEADER = "# Agclio managed resolver\n"
    internal enum class Result { MANAGED, GUEST_OWNED, UNSAFE_PATH }

    fun normalizeServers(input: List<String>): List<String> = input.mapNotNull { raw ->
        val value = raw.trim()
        if (':' in value && value.matches(Regex("[0-9a-fA-F:.]+"))) {
            runCatching {
                val address = InetAddress.getByName(value)
                address.hostAddress?.takeUnless { address.isLinkLocalAddress || '%' in it }
            }.getOrNull()
        } else {
            val parts = value.split('.')
            if (parts.size == 4 && parts.all { it.matches(Regex("[0-9]{1,3}")) && it.toInt() in 0..255 })
                parts.joinToString(".") { it.toInt().toString() } else null
        }
    }.distinct().take(3)

    private fun readSmall(path: Path): String? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES) return null
        val data = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        return if (data.size <= MAX_BYTES) data.decodeToString() else null
    }

    private fun paths(root: File): Pair<Path, Path>? {
        val parent = root.parentFile ?: return null
        val base = parent.parentFile ?: return null
        val etc = File(root, "etc")
        if (listOf(base, parent, root, etc).any { !Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }) return null
        return etc.toPath().resolve("resolv.conf") to parent.toPath().resolve("android-resolver-owner")
    }

    fun ownership(root: File): Result {
        val (resolver, receipt) = paths(root) ?: return Result.UNSAFE_PATH
        if (!Files.exists(resolver, NOFOLLOW_LINKS) && !Files.exists(receipt, NOFOLLOW_LINKS)) return Result.MANAGED
        val previous = readSmall(receipt) ?: return Result.GUEST_OWNED
        val actual = readSmall(resolver) ?: return Result.GUEST_OWNED
        return if (previous.startsWith(HEADER) && previous == actual) Result.MANAGED else Result.GUEST_OWNED
    }

    private fun atomicWrite(path: Path, value: String, guestReadable: Boolean = false) {
        val temp = Files.createTempFile(path.parent, ".agclio-dns-", ".tmp")
        try {
            Files.writeString(temp, value)
            if (guestReadable) Files.setPosixFilePermissions(temp,
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }

    fun update(root: File, servers: List<String>): Result {
        val (resolver, receipt) = paths(root) ?: return Result.UNSAFE_PATH
        val owner = ownership(root)
        if (owner != Result.MANAGED) return owner
        val content = HEADER + normalizeServers(servers).joinToString("") { "nameserver $it\n" }
        val previous = readSmall(receipt)
        if (previous == null) {
            // Never replace a guest resolver that appeared since the ownership check.
            try { Files.writeString(resolver, content, CREATE_NEW, WRITE, NOFOLLOW_LINKS) }
            catch (_: FileAlreadyExistsException) { return Result.GUEST_OWNED }
        } else {
            if (previous == content) return Result.MANAGED
            if (ownership(root) != Result.MANAGED) return Result.GUEST_OWNED
            atomicWrite(resolver, content, guestReadable = true)
        }
        // If the process stops between these writes the next run conservatively
        // treats the resolver as guest-owned, instead of overwriting unknown data.
        atomicWrite(receipt, content)
        return Result.MANAGED
    }
}
