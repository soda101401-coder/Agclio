package com.agclio.data.local

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

enum class LinuxMaintenanceOperation { INSTALL, RESET, DELETE, REPAIR, RECOVER, RESTORE }

/** Private durable intent, sibling staging and retired directory. Caller owns
 * the exclusive environment and DNS writer gates throughout. Unknown paths
 * are never traversed or cleaned. No guest is executed during provisioning. */
internal class LinuxMaintenanceTransaction private constructor(
    private val parent: Path, private val journal: Path, private val distro: LinuxTerminalRuntime,
    private val id: String, private val operation: LinuxMaintenanceOperation,
    private val oldIdentity: String?, private var candidateIdentity: String?, private var phase: String,
    private var recordedImage: String
) {
    val destination: Path = parent.resolve(distro.container)
    val stage: Path = parent.resolve(".stage-" + id)
    private val retired: Path = parent.resolve(".retired-" + id)

    companion object {
        private fun safeDir(file: File): Path {
            val p = file.absoluteFile.toPath()
            require(file.canonicalFile == file.absoluteFile) { "Unsafe maintenance directory" }
            if (!Files.exists(p, NOFOLLOW_LINKS)) try { Files.createDirectory(p) }
            catch (_: java.nio.file.FileAlreadyExistsException) { /* concurrent distro setup */ }
            require(Files.isDirectory(p, NOFOLLOW_LINKS)) { "Unsafe maintenance directory" }
            return p
        }
        private fun parent(context: Context) = safeDir(File(context.filesDir.canonicalFile, "linux-runtimes"))
        private fun journal(context: Context, distro: LinuxTerminalRuntime) =
            safeDir(File(context.noBackupFilesDir.canonicalFile, "linux-maintenance-v1")).resolve(distro.container + ".json")

        fun pending(context: Context, distro: LinuxTerminalRuntime): Boolean = pending(context, distro.container)

        internal fun pending(context: Context, environment: String): Boolean =
            !Files.notExists(File(context.noBackupFilesDir, "linux-maintenance-v1/$environment.json").toPath(), NOFOLLOW_LINKS)

        fun describe(context: Context, distro: LinuxTerminalRuntime): String? {
            if (!pending(context, distro)) return null
            return runCatching { load(context, distro).let { "${it.operation} / ${it.phase} / ${it.id}" } }
                .getOrDefault("Unreadable maintenance journal; manual recovery required")
        }

        fun environmentIdentity(context: Context, distro: LinuxTerminalRuntime): String? =
            identity(File(context.filesDir.canonicalFile, "linux-runtimes/${distro.container}").toPath())

        private fun identity(path: Path): String? {
            if (Files.notExists(path, NOFOLLOW_LINKS)) return null
            require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toFile().canonicalFile == path.toFile().absoluteFile) {
                "Unexpected maintenance directory: ${path.fileName}"
            }
            val stat = Os.lstat(path.toString())
            return "${stat.st_dev}:${stat.st_ino}"
        }

        fun begin(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation,
            image: String = distro.image): LinuxMaintenanceTransaction {
            require(LinuxSystemBindings.validInstalledImage(image, distro.image))
            require(operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET, LinuxMaintenanceOperation.DELETE, LinuxMaintenanceOperation.REPAIR, LinuxMaintenanceOperation.RESTORE))
            val parent = parent(context)
            val journal = journal(context, distro)
            require(Files.notExists(journal, NOFOLLOW_LINKS)) { "Interrupted maintenance; recover first" }
            val old = identity(parent.resolve(distro.container))
            require(operation == LinuxMaintenanceOperation.RESTORE || (operation == LinuxMaintenanceOperation.INSTALL) == (old == null)) { "Environment presence changed; inspect first" }
            val txn = LinuxMaintenanceTransaction(parent, journal, distro, UUID.randomUUID().toString(),
                operation, old, null, "PREPARING", image)
            txn.persist()
            if (operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET, LinuxMaintenanceOperation.RESTORE)) {
                Files.createDirectory(txn.stage)
                Os.chmod(txn.stage.toString(), 448)
                txn.candidateIdentity = identity(txn.stage)
                txn.persist()
            }
            return txn
        }

        fun load(context: Context, distro: LinuxTerminalRuntime): LinuxMaintenanceTransaction {
            val journal = journal(context, distro)
            require(Files.isRegularFile(journal, NOFOLLOW_LINKS) && Files.size(journal) in 1..4096)
            val j = JSONObject(Files.newInputStream(journal, NOFOLLOW_LINKS).use { it.readNBytes(4097).decodeToString() })
            require(j.getInt("version") == 1 && j.getString("environment") == distro.container)
            val id = j.getString("id")
            require(UUID.fromString(id).toString() == id)
            val op = LinuxMaintenanceOperation.valueOf(j.getString("operation"))
            require(op in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET, LinuxMaintenanceOperation.DELETE, LinuxMaintenanceOperation.REPAIR, LinuxMaintenanceOperation.RESTORE))
            val phase = j.getString("phase")
            require(phase in setOf("PREPARING", "READY", "COMMITTED"))
            fun key(name: String): String? = if (j.isNull(name)) null else j.getString(name).also {
                require(it.matches(Regex("-?[0-9]+:-?[0-9]+")))
            }
            val old = key("old")
            val candidate = key("candidate")
            require(op == LinuxMaintenanceOperation.RESTORE || (op == LinuxMaintenanceOperation.INSTALL) == (old == null))
            require(op !in setOf(LinuxMaintenanceOperation.DELETE, LinuxMaintenanceOperation.REPAIR) || candidate == null)
            require(phase == "PREPARING" || op in setOf(LinuxMaintenanceOperation.DELETE, LinuxMaintenanceOperation.REPAIR) || candidate != null)
            val image = j.getString("image")
            require(LinuxSystemBindings.validInstalledImage(image, distro.image)) { "Unknown maintenance image" }
            return LinuxMaintenanceTransaction(parent(context), journal, distro, id, op, old, candidate, phase, image)
        }
    }

    private fun persist() {
        val j = JSONObject().put("version", 1).put("environment", distro.container).put("id", id)
            .put("operation", operation.name).put("phase", phase).put("image", recordedImage)
            .put("old", oldIdentity ?: JSONObject.NULL).put("candidate", candidateIdentity ?: JSONObject.NULL)
        val temp = Files.createTempFile(journal.parent, ".maintenance-", ".tmp")
        try {
            Files.writeString(temp, j.toString())
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            Files.move(temp, journal, ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory(journal.parent)
        } finally { Files.deleteIfExists(temp) }
    }

    private fun move(from: Path, to: Path, expected: String) {
        require(identity(from) == expected && identity(to) == null) { "Maintenance path identity changed" }
        Files.move(from, to, ATOMIC_MOVE)
        syncDirectory(parent)
    }

    /** Bind the selected verified artifact to the existing journal before publication. */
    fun recordProvisionedImage(image: String) {
        require(phase == "PREPARING" && operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET))
        require(candidateIdentity != null && identity(stage) == candidateIdentity)
        require(LinuxSystemBindings.validInstalledImage(image, distro.image) &&
            LinuxInstalledImageReceipt.read(stage, distro) == image &&
            Files.readString(stage.resolve("image")).trim() == image)
        if (image != recordedImage) {
            recordedImage = image
            persist()
        }
    }

    /** Cancellation is checked by the installer before this non-suspending boundary. */
    fun publish(remove: (Path) -> Unit, committedCleanup: (LinuxMaintenanceOperation) -> Unit) {
        require(phase == "PREPARING" && identity(destination) == oldIdentity)
        if (operation == LinuxMaintenanceOperation.REPAIR) {
            // Idempotent, non-destructive repair never moves the guest.
            phase = "COMMITTED"
            persist()
            recover(remove, committedCleanup)
            return
        }
        if (operation != LinuxMaintenanceOperation.DELETE) {
            require(candidateIdentity != null && identity(stage) == candidateIdentity)
        }
        phase = "READY"
        persist()
        if (oldIdentity != null) move(destination, retired, oldIdentity)
        candidateIdentity?.let { move(stage, destination, it) }
        phase = "COMMITTED"
        persist()
        recover(remove, committedCleanup)
    }

    /** Only known directory identities are touched. Before the durable commit
     * point, rollback to the original environment; afterwards finish cleanup.
     * A failed cleanup leaves the journal so future operations fail closed. */
    fun recover(remove: (Path) -> Unit, committedCleanup: (LinuxMaintenanceOperation) -> Unit) {
        syncDirectory(journal.parent)
        val live = identity(destination)
        val staged = identity(stage)
        val saved = identity(retired)
        require(live == null || live == oldIdentity || live == candidateIdentity)
        require(staged == null || staged == candidateIdentity && candidateIdentity != null)
        require(saved == null || saved == oldIdentity && oldIdentity != null)
        if (operation == LinuxMaintenanceOperation.REPAIR) {
            require(live == oldIdentity && staged == null && saved == null) { "Repair environment identity changed" }
            Files.delete(journal)
            syncDirectory(journal.parent)
            return
        }
        if (phase == "COMMITTED") {
            require(live == candidateIdentity && staged == null) { "Committed environment identity mismatch" }
            if (live != null) {
                val marker = destination.resolve("image")
                require(Files.isRegularFile(marker, NOFOLLOW_LINKS) && Files.size(marker) in 1..256 &&
                    Files.readString(marker).trim() == recordedImage &&
                    (!LinuxInstalledImageReceipt.present(destination) ||
                        LinuxInstalledImageReceipt.read(destination, distro) == recordedImage) &&
                    LinuxRootfsIdentity.incompatibility(destination.resolve("rootfs").toFile(), distro.libc) == null) {
                    "Committed candidate no longer validates; preserve previous environment"
                }
            }
            // Cleanup belongs to the committed transaction, not the preparation
            // phase; repeat it safely if interrupted before journal removal.
            committedCleanup(operation)
            if (saved != null) remove(retired)
        } else {
            if (live != null && live == candidateIdentity) {
                require(staged == null)
                move(destination, stage, live)
            }
            if (saved != null) {
                require(identity(destination) == null)
                move(retired, destination, saved)
            }
            require(identity(destination) == oldIdentity) { "Original environment cannot be confirmed" }
            if (identity(stage) != null) {
                require(identity(stage) == candidateIdentity && candidateIdentity != null)
                remove(stage)
            }
        }
        require(identity(stage) == null && identity(retired) == null)
        syncDirectory(parent)
        Files.delete(journal)
        syncDirectory(journal.parent)
    }
}
