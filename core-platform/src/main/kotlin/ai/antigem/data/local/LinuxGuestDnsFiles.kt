package ai.antigem.data.local

import java.io.File
import java.net.InetAddress
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/** Exact receipt and recovery journal outside rootfs. All writers are serialized
 * by LinuxGuestDns. Not an isolation boundary against a same-UID guest. */
internal object LinuxGuestDnsFiles {
    private const val MAX_BYTES = 65536
    private const val HEADER = "# Agclio managed resolver\n"
    internal enum class Result { MANAGED, GUEST_OWNED, UNSAFE_PATH }
    internal enum class Resolver { MISSING, FILE, LINK, BROKEN_LINK, SYSTEMD_STUB, UNSAFE }

    fun normalizeServers(input: List<String>): List<String> = input.mapNotNull { raw ->
        val value = raw.trim()
        if (':' in value && value.matches(Regex("[0-9a-fA-F:.]+"))) {
            runCatching {
                val address = InetAddress.getByName(value)
                address.hostAddress?.takeUnless { address.isLinkLocalAddress || address.isAnyLocalAddress ||
                    address.isMulticastAddress || '%' in it }
            }.getOrNull()
        } else {
            val parts = value.split('.')
            if (parts.size == 4 && parts.all { it.matches(Regex("[0-9]{1,3}")) && it.toInt() in 0..255 }) {
                val octets = parts.map(String::toInt)
                if (octets[0] == 0 || octets[0] >= 224 || octets[0] == 169 && octets[1] == 254)
                    null else octets.joinToString(".")
            } else null
        }
    }.distinct().take(3)

    /** Translate DNS suffixes as data, never as resolver directives. */
    fun normalizeDomains(input: List<String>): List<String> = input.mapNotNull { raw ->
        val domain = raw.trim().removeSuffix(".")
        if (domain.length in 1..253 && domain.split('.').all { label ->
                label.length in 1..63 && label.matches(Regex("[A-Za-z0-9_](?:[A-Za-z0-9_-]*[A-Za-z0-9_])?"))
            }) domain.lowercase(java.util.Locale.ROOT) else null
    }.distinct().take(6)

    private data class Locations(val resolver: Path, val receipt: Path, val journal: Path, val backup: Path)
    private fun paths(root: File, termux: Boolean = false): Locations? {
        val parent = root.parentFile ?: return null
        val base = parent.parentFile ?: return null
        val etc = File(root, "etc")
        if (listOf(base, parent, root, etc).any { !Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }) return null
        // Android's app data directory itself may have an alias. Only trust
        // the fixed environment hierarchy below its canonical base.
        val canonicalBase = base.canonicalFile
        val canonicalParent = parent.canonicalFile
        val canonicalRoot = root.canonicalFile
        if (canonicalParent != File(canonicalBase, parent.name) ||
            canonicalRoot != File(canonicalParent, root.name) ||
            etc.canonicalFile != File(canonicalRoot, "etc")) return null
        // Termux metadata travels with its prefix across atomic install/repair swaps.
        val env = if (termux) canonicalRoot.toPath() else canonicalParent.toPath()
        return Locations(etc.canonicalFile.toPath().resolve("resolv.conf"), env.resolve("android-resolver-owner"),
            env.resolve("android-resolver-pending"), env.resolve("android-resolver-original"))
    }

    // Missing, regular bytes+mode, or symlink target itself. Never follow the link
    // when backing up, replacing or restoring. Metadata must be a regular file.
    private data class Entry(val kind: String, val payload: String = "", val mode: String = "rw-r--r--") {
        fun encode() = kind + ":" + mode + ":" + payload
        companion object {
            fun decode(value: String): Entry {
                val pieces = value.split(':', limit = 3)
                require(pieces.size == 3 && pieces[0] in setOf("missing", "file", "link"))
                PosixFilePermissions.fromString(pieces[1])
                Base64.getDecoder().decode(pieces[2])
                return Entry(pieces[0], pieces[2], pieces[1])
            }
        }
    }
    private fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun bytes(value: String) = Base64.getDecoder().decode(value)
    private fun readBytes(path: Path, limit: Int = MAX_BYTES): ByteArray {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= limit) { "Unsafe resolver metadata" }
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            .also { require(it.size <= limit) }
    }
    private fun entry(path: Path): Entry = when {
        Files.notExists(path, NOFOLLOW_LINKS) -> Entry("missing")
        Files.isSymbolicLink(path) -> Entry("link", encoded(Files.readSymbolicLink(path).toString().toByteArray()))
        else -> Entry("file", encoded(readBytes(path)), PosixFilePermissions.toString(
            Files.getPosixFilePermissions(path, NOFOLLOW_LINKS)))
    }
    private fun metadata(path: Path, limit: Int = 256 * 1024): String? =
        if (Files.notExists(path, NOFOLLOW_LINKS)) null else readBytes(path, limit).decodeToString()
    private fun managed(content: String) = Entry("file", encoded(content.toByteArray()))
    private fun receiptMatches(resolver: Entry, receipt: String?) =
        resolver.kind == "file" && resolver.mode == "rw-r--r--" && receipt != null && receipt.startsWith(HEADER) &&
            resolver.payload == encoded(receipt.toByteArray())

    private fun publish(path: Path, value: Entry) {
        if (value.kind == "missing") { Files.deleteIfExists(path); return }
        val temp = Files.createTempFile(path.parent, ".agclio-dns-", ".tmp")
        try {
            when (value.kind) {
                "link" -> {
                    Files.delete(temp)
                    Files.createSymbolicLink(temp, Paths.get(bytes(value.payload).decodeToString()))
                }
                "file" -> {
                    Files.write(temp, bytes(value.payload))
                    Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString(value.mode))
                    java.nio.channels.FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
                }
                else -> error("Invalid resolver entry")
            }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }
    private fun writeMetadata(path: Path, value: String?) {
        require(Files.notExists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            "Unsafe resolver metadata path"
        }
        publish(path, if (value == null) Entry("missing") else Entry("file", encoded(value.toByteArray()), "rw-------"))
    }

    private fun policyPath(root: File): Path =
        requireNotNull(paths(root)) { "Unsafe DNS policy directory" }.receipt.resolveSibling("android-resolver-policy")

    private fun checkedPolicy(value: String?): String? {
        if (value == null || value == "auto") return null
        if (value == "guest" || value == "android") return value
        val parts = value.split(',')
        require(parts.size in 1..3 && parts.all { normalizeServers(listOf(it)).isNotEmpty() }) {
            "Invalid environment DNS policy"
        }
        return normalizeServers(parts).joinToString(",")
    }

    /** Existing environments without a policy may read the old preference;
     * fresh or reset candidates always carry an explicit AUTO record. */
    fun readPolicy(root: File, legacy: () -> String?): String? {
        val path = policyPath(root)
        val stored = metadata(path, 512)
        return checkedPolicy(stored ?: legacy())
    }

    fun writePolicy(root: File, value: String?) {
        writeMetadata(policyPath(root), checkedPolicy(value) ?: "auto")
    }

    /** Snapshot metadata without modifying the live resolver. A pending
     * DNS transaction requires resolution before the environment is backed up. */
    fun backupMetadata(root: File, legacy: () -> String?): org.json.JSONObject {
        val p = requireNotNull(paths(root)) { "Unsafe resolver directory" }
        require(Files.notExists(p.journal, NOFOLLOW_LINKS)) { "Interrupted DNS transaction; repair before backup" }
        val original = metadata(p.backup)
        if (original != null) Entry.decode(original)
        val owner = metadata(p.receipt, MAX_BYTES)
        if (owner != null) require(owner.startsWith(HEADER))
        entry(p.resolver)
        return org.json.JSONObject().put("policy", readPolicy(root, legacy) ?: "auto")
            .put("owner", owner ?: org.json.JSONObject.NULL)
            .put("original", original ?: org.json.JSONObject.NULL)
            .also { validateBackupMetadata(it) }
    }

    private data class BackupMetadata(val policy: String?, val owner: String?, val original: String?)

    fun validateBackupMetadata(value: org.json.JSONObject) { parseBackupMetadata(value) }

    private fun parseBackupMetadata(value: org.json.JSONObject): BackupMetadata {
        val policy = checkedPolicy(value.getString("policy"))
        val owner = if (value.isNull("owner")) null else value.getString("owner")
        val original = if (value.isNull("original")) null else value.getString("original")
        require(owner == null || owner.toByteArray().size <= MAX_BYTES && owner.startsWith(HEADER))
        if (original != null) {
            require(original.toByteArray().size <= 256 * 1024)
            val decoded = Entry.decode(original)
            val payload = bytes(decoded.payload)
            require(payload.size <= MAX_BYTES)
            if (decoded.kind == "missing") require(payload.isEmpty())
            if (decoded.kind == "link") require(payload.isNotEmpty() && !payload.decodeToString().contains('\u0000'))
        }
        return BackupMetadata(policy, owner, original)
    }

    /** Fresh staging only. Preserve ownership receipt and original, never
     * overwrite the restored resolver or adopt a guest-modified file. */
    fun restoreMetadata(root: File, value: org.json.JSONObject) {
        val p = requireNotNull(paths(root)) { "Unsafe restored resolver directory" }
        require(Files.notExists(p.journal, NOFOLLOW_LINKS))
        val backup = parseBackupMetadata(value)
        entry(p.resolver)
        writePolicy(root, backup.policy)
        writeMetadata(p.receipt, backup.owner)
        writeMetadata(p.backup, backup.original)
    }

    // A pending record is written before replacement. Only exact before/after
    // entries can be recovered. Unknown guest modifications are never overwritten.
    private data class Change(val before: Entry, val after: Entry, val receipt: String?, val restore: Boolean) {
        fun encode() = listOf("v1", before.encode(), after.encode(),
            receipt?.let { encoded(it.toByteArray()) } ?: "-", if (restore) "restore" else "update").joinToString("\n")
        companion object {
            fun decode(value: String): Change {
                val lines = value.split('\n')
                require(lines.size == 5 && lines[0] == "v1" && lines[4] in setOf("restore", "update"))
                return Change(Entry.decode(lines[1]), Entry.decode(lines[2]),
                    lines[3].takeUnless { it == "-" }?.let { bytes(it).decodeToString() }, lines[4] == "restore")
            }
        }
    }
    private fun finish(p: Locations, change: Change) {
        writeMetadata(p.receipt, change.receipt)
        if (change.restore) Files.deleteIfExists(p.backup)
        Files.deleteIfExists(p.journal)
    }
    private fun recover(p: Locations): Boolean {
        val pending = metadata(p.journal) ?: return true
        val change = Change.decode(pending)
        when (entry(p.resolver)) {
            change.after -> finish(p, change)
            change.before -> Files.deleteIfExists(p.journal)
            else -> return false
        }
        return true
    }
    private fun transact(p: Locations, change: Change) {
        require(entry(p.resolver) == change.before) { "Guest resolver changed" }
        writeMetadata(p.journal, change.encode())
        require(entry(p.resolver) == change.before) { "Guest resolver changed during update" }
        // For a previously absent file, CREATE_NEW preserves a concurrently
        // created guest file. Other replacements have same-UID race limitations.
        if (change.before.kind == "missing" && change.after.kind == "file") {
            try {
                java.nio.channels.FileChannel.open(p.resolver,
                    setOf(java.nio.file.StandardOpenOption.CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(change.after.mode))).use { channel ->
                    val buffer = java.nio.ByteBuffer.wrap(bytes(change.after.payload))
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                // FileChannel CREATE_NEW applies the Android process umask (often 0077),
                // stripping group/other read bits before the post-write verification.
                Files.setPosixFilePermissions(p.resolver, PosixFilePermissions.fromString(change.after.mode))
            } catch (failure: FileAlreadyExistsException) {
                // No resolver bytes were written by this transaction. Do not
                // strand a journal claiming a concurrent guest creation.
                Files.deleteIfExists(p.journal)
                throw failure
            }
        } else publish(p.resolver, change.after)
        require(entry(p.resolver) == change.after) { "Guest resolver changed before receipt publication" }
        finish(p, change)
    }

    fun ownership(root: File): Result = paths(root)?.let(::ownership) ?: Result.UNSAFE_PATH

    private fun ownership(p: Locations): Result {
        if (!recover(p)) return Result.GUEST_OWNED
        val current = entry(p.resolver)
        val previous = metadata(p.receipt)
        return if (current.kind == "missing" && previous == null ||
            receiptMatches(current, previous)) Result.MANAGED else Result.GUEST_OWNED
    }

    fun resolver(root: File): Resolver {
        val p = paths(root) ?: return Resolver.UNSAFE
        return when {
            Files.notExists(p.resolver, NOFOLLOW_LINKS) -> Resolver.MISSING
            Files.isSymbolicLink(p.resolver) -> {
                val target = LinuxRootfsIdentity.resolve(root, "/etc/resolv.conf")
                if (target == null || !target.isFile) Resolver.BROKEN_LINK
                else if (target.absolutePath.startsWith(root.canonicalPath + "/run/systemd/resolve/"))
                    Resolver.SYSTEMD_STUB else Resolver.LINK
            }
            Files.isRegularFile(p.resolver, NOFOLLOW_LINKS) -> Resolver.FILE
            else -> Resolver.UNSAFE
        }
    }

    fun configuredServers(root: File): List<String> = runCatching {
        val p = paths(root) ?: return emptyList()
        normalizeServers(metadata(p.resolver, MAX_BYTES).orEmpty().lineSequence()
            .map { it.substringBefore('#').trim().split(Regex("\\s+")) }
            .filter { it.size == 2 && it[0] == "nameserver" }.map { it[1] }.toList())
    }.getOrDefault(emptyList())

    fun hasBackup(root: File): Boolean = paths(root)?.let {
        Files.isRegularFile(it.backup, NOFOLLOW_LINKS)
    } ?: false
    private fun content(servers: List<String>, domains: List<String>) = buildString {
        append(HEADER)
        normalizeServers(servers).forEach { append("nameserver $it\n") }
        val search = normalizeDomains(domains)
        if (search.isNotEmpty()) append("search ").append(search.joinToString(" ")).append('\n')
    }

    fun update(root: File, servers: List<String>, domains: List<String> = emptyList()): Result =
        paths(root)?.let { update(it, servers, domains) } ?: Result.UNSAFE_PATH

    /** Reuse the resolver ownership protocol for Termux's prefix. Only the
     * exact old app-generated default is migrated; arbitrary edits are preserved. */
    fun updateTermux(root: File, servers: List<String>, domains: List<String> = emptyList()): Result {
        val p = paths(root, termux = true) ?: return Result.UNSAFE_PATH
        if (normalizeServers(servers).isEmpty()) return ownership(p)
        if (metadata(p.receipt) == null && metadata(p.backup) == null && !Files.exists(p.journal, NOFOLLOW_LINKS) &&
            entry(p.resolver) == managed("nameserver 8.8.8.8\nnameserver 8.8.4.4\nnameserver 1.1.1.1\n")) {
            return takeover(p, servers, domains)
        }
        return update(p, servers, domains)
    }

    private fun update(p: Locations, servers: List<String>, domains: List<String>): Result {
        val owner = ownership(p)
        if (owner != Result.MANAGED) return owner
        val addresses = normalizeServers(servers)
        // Missing link information is not permission to erase a working resolver.
        if (addresses.isEmpty()) return Result.MANAGED
        val next = content(addresses, domains)
        val current = entry(p.resolver)
        if (!(current.kind == "missing" && metadata(p.receipt) == null || receiptMatches(current, metadata(p.receipt))))
            return Result.GUEST_OWNED
        if (current == managed(next) && receiptMatches(current, metadata(p.receipt))) return Result.MANAGED
        // Preserve absence before the first automatic adoption too.
        if (current.kind == "missing" && !Files.isRegularFile(p.backup, NOFOLLOW_LINKS)) writeMetadata(p.backup, current.encode())
        try { transact(p, Change(current, managed(next), next, false)) }
        catch (_: FileAlreadyExistsException) { return Result.GUEST_OWNED }
        return Result.MANAGED
    }

    fun takeover(root: File, servers: List<String>, domains: List<String> = emptyList()): Result =
        paths(root)?.let { takeover(it, servers, domains) } ?: Result.UNSAFE_PATH

    private fun takeover(p: Locations, servers: List<String>, domains: List<String>): Result {
        require(recover(p)) { "Unresolved resolver transaction; preserve guest changes" }
        val addresses = normalizeServers(servers)
        require(addresses.isNotEmpty()) { "No usable DNS addresses; enter explicit servers or retain guest DNS" }
        val current = entry(p.resolver)
        if (!receiptMatches(current, metadata(p.receipt))) {
            val saved = metadata(p.backup)
            if (saved == null) writeMetadata(p.backup, current.encode())
            else require(current == Entry.decode(saved)) {
                "Guest resolver has changed since the original backup; preserve both before another takeover"
            }
        }
        val next = content(addresses, domains)
        transact(p, Change(current, managed(next), next, false))
        return Result.MANAGED
    }

    /** Restore only an unmodified managed file; never overwrite guest edits. */
    fun restore(root: File) {
        val p = requireNotNull(paths(root)) { "Unsafe resolver directory" }
        require(recover(p)) { "Unresolved resolver transaction" }
        val original = Entry.decode(requireNotNull(metadata(p.backup)) { "No original resolver backup" })
        val current = entry(p.resolver)
        require(receiptMatches(current, metadata(p.receipt)) || current == original) {
            "Guest modified resolver; restore refused"
        }
        transact(p, Change(current, original, null, true))
    }
}
