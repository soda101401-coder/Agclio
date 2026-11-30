package ai.antigem.data.local

import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** PRoot system bindings, separate from user files and shared component projections. */
internal object LinuxSystemBindings {
    private val devices = listOf("null", "zero", "random", "urandom", "tty", "ptmx", "pts")
    private val lock = Any()

    val bootTimeSeconds: Long by lazy {
        (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000L
    }

    fun validInstalledImage(record: String, catalog: String): Boolean {
        // A catalog digest update is not an uninstall. Still reject a record
        // from another distribution/tag or a malformed digest.
        return record.substringBefore('@') == catalog.substringBefore('@') &&
            record.count { it == '@' } == 1 &&
            record.substringAfter('@').matches(Regex("sha256:[0-9a-f]{64}"))
    }

    fun deviceBinds(hostDev: File): List<String> = devices.mapNotNull { name ->
        val source = File(hostDev, name)
        if (source.exists()) "${source.absolutePath}:/dev/$name" else null
    }

    private fun readable(file: File): Boolean = try {
        file.inputStream().use { it.read() >= 0 }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    // Process tools require btime and parsable CPU/load fields. These are
    // compatibility placeholders, NOT device CPU/load telemetry.
    internal fun procFallbacks(hostProc: File, bootSeconds: Long): Map<String, String> =
        linkedMapOf(
            "stat" to ("cpu  0 0 0 0 0 0 0 0 0 0\n" +
                "cpu0 0 0 0 0 0 0 0 0 0 0\n" +
                "intr 0\nctxt 0\nbtime $bootSeconds\nprocesses 0\n" +
                "procs_running 0\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n"),
            "loadavg" to "0.00 0.00 0.00 0/0 0\n"
        ).filterKeys { !readable(File(hostProc, it)) }

    fun prepareProcFallbacks(root: File, hostProc: File, bootSeconds: Long): List<String> = synchronized(lock) {
        val fallbacks = procFallbacks(hostProc, bootSeconds)
        if (fallbacks.isEmpty()) return@synchronized emptyList()
        val parent = requireNotNull(root.parentFile).absoluteFile
        // Android may spell app data through /data/user/0 or /data/data.
        // Check the environment directory itself and its private parent, not
        // string equality of the framework-supplied absolute and canonical paths.
        require(Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(requireNotNull(parent.parentFile).toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
            "Linux compatibility directory has an unsafe parent"
        }
        val dir = File(parent, "proc-compat").toPath()
        if (!Files.exists(dir, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(dir) } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(dir, NOFOLLOW_LINKS)) { "Linux proc compatibility path is not a directory" }
        fallbacks.map { (name, content) ->
            val destination = dir.resolve(name)
            require(!Files.exists(destination, NOFOLLOW_LINKS) ||
                Files.isRegularFile(destination, NOFOLLOW_LINKS)) { "Unsafe proc compatibility file: $name" }
            if (!Files.isRegularFile(destination, NOFOLLOW_LINKS) ||
                Files.size(destination) != content.toByteArray().size.toLong() ||
                Files.readString(destination) != content) {
                val temp = Files.createTempFile(dir, ".$name-", ".tmp")
                try {
                    Files.writeString(temp, content)
                    Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            "${destination.toAbsolutePath()}:/proc/$name"
        }
    }
}
