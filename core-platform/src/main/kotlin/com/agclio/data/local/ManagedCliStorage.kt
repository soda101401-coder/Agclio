package com.agclio.data.local

import android.content.Context
import android.system.Os
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Storage of the immutable CLI generations installed inside a local environment. */
object ManagedCliStorage {
    private const val DIRECTORY = ".local/share/agclio/cli"
    private const val MARKER = ".agclio-source-sha256"
    private val environmentName = Regex("[a-z0-9][a-z0-9-]{0,79}")
    private val segment = Regex("[a-zA-Z0-9._+-]{1,128}")
    private val generationName = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val digest = Regex("[a-f0-9]{64}")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class InactiveGeneration internal constructor(
        val environment: String,
        val environmentTitle: String,
        val tool: String,
        val version: String,
        val generation: String,
        val bytes: Long,
        internal val homeIdentity: String,
        internal val identity: String,
    ) {
        val id: String get() = "guest-cli:$environment:$tool:$version:$generation"
    }

    internal data class Home(val directory: File, val environment: String, val title: String, val identity: String)

    private fun home(context: Context, environment: String): Home? {
        require(environmentName.matches(environment))
        val known = LinuxTerminalRuntime.entries.firstOrNull { it.container == environment }
        val directory = if (environment == "termux") {
            File(context.filesDir.canonicalFile, "home")
        } else {
            // Catalog upgrades can retire an image ID while its on-disk environment
            // is still present. Its original lease directory remains authoritative.
            val location = File(LinuxEnvironmentManager.base(context), environment)
            val image = File(location, "image").toPath()
            if (!location.isDirectDirectory() || !Files.isRegularFile(image, NOFOLLOW_LINKS) ||
                Files.size(image) !in 1L..256L || LinuxMaintenanceTransaction.pending(context, environment)) return null
            File(location, "rootfs/root")
        }
        if (!directory.isDirectDirectory()) return null
        val title = known?.title ?: if (environment == "termux") "Termux" else environment.removePrefix("agclio-")
        return Home(directory, environment, title, directory.identity())
    }

    fun scan(context: Context): List<InactiveGeneration> {
        val targets = LinuxEnvironmentManager.base(context).directDirectories().map { it.name }
            .filter { it != "termux" && environmentName.matches(it) }
        return (targets + "termux").flatMap { environment ->
            runCatching {
                val home = home(context, environment) ?: return@runCatching emptyList()
                File(home.directory, DIRECTORY).directDirectories().flatMap { tool ->
                    runCatching { inactive(home, tool.name, measure = true) }
                        .onFailure { Log.w("ManagedCliStorage", "Could not scan managed CLI ${tool.name}", it) }
                        .getOrDefault(emptyList())
                }
            }.onFailure { Log.w("ManagedCliStorage", "Could not scan managed CLI storage", it) }.getOrDefault(emptyList())
        }
    }

    /** Recheck ownership against the current alias under the existing exclusive execution lease. */
    fun remove(context: Context, candidate: InactiveGeneration): Long =
        withIdleHome(context, candidate.environment) { home ->
            check(home.identity == candidate.homeIdentity) { "CLI environment changed" }
            val dir = generation(home, candidate.tool, candidate.version, candidate.generation)
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) return@withIdleHome 0L
            val protected = checkNotNull(protectedGenerations(home, candidate.tool)) { "CLI selection cannot be verified" }
            check(dir !in protected && validGeneration(dir) && dir.identity() == candidate.identity) {
                "CLI generation changed or is selected"
            }
            walkGeneration(dir, delete = true)
        }

    private fun withIdleHome(context: Context, environment: String, block: (Home) -> Long): Long =
        LinuxEnvironmentLease.maintenance(context, environment).use {
            block(checkNotNull(home(context, environment)) { "CLI environment is unavailable" })
        }

    /** Queue only after the new selection has executed successfully in the target environment. */
    internal fun queueVerifiedUpdate(context: Context, distro: LinuxTerminalRuntime, tool: String, executable: String,
        duplicateMigrationOnly: Boolean = false) {
        try {
            require(validSegment(tool))
            val home = home(context, distro.container) ?: return
            val active = activeGeneration(home, tool) ?: return
            val payload = File(active, "package").relativeTo(home.directory).invariantSeparatorsPath
            if (!executable.startsWith("/root/$payload/")) return
            val queue = queueDirectory(context, distro)
            Files.createDirectories(queue.toPath())
            check(queue.isDirectDirectory())
            val record = JSONObject().put("homeIdentity", home.identity)
                .put("version", checkNotNull(active.parentFile).name).put("generation", active.name)
                .put("identity", active.identity()).put("duplicateMigrationOnly", duplicateMigrationOnly)
            val file = AtomicFile(File(queue, "$tool.json"))
            val output = file.startWrite()
            try {
                output.write(record.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
        } catch (failure: Exception) {
            Log.w("ManagedCliStorage", "Could not queue old CLI cleanup", failure)
        }
    }

    internal fun schedulePending(context: Context, distro: LinuxTerminalRuntime) {
        val app = context.applicationContext
        scope.launch { tryPending(app, distro) }
    }

    /** Called outside a shared lifetime lease. A busy environment keeps its retirement records for retry. */
    private fun tryPending(context: Context, distro: LinuxTerminalRuntime) {
        val queue = queueDirectory(context, distro)
        try {
            if (!queue.isDirectDirectory() || queue.list().isNullOrEmpty()) return
            withIdleHome(context, distro.container) { home ->
                queue.listFiles().orEmpty().forEach { entry ->
                    val tool = entry.name.removeSuffix(".json")
                    if (!entry.name.endsWith(".json") || !validSegment(tool) ||
                        !Files.isRegularFile(entry.toPath(), NOFOLLOW_LINKS)) return@forEach
                    val record = JSONObject(entry.readText())
                    val active = activeGeneration(home, tool)
                    if (active != null && home.identity == record.getString("homeIdentity") &&
                        active.parentFile?.name == record.getString("version") &&
                        active.name == record.getString("generation") && active.identity() == record.getString("identity")) {
                        inactive(home, tool, measure = false).forEach candidateLoop@{ candidate ->
                            val dir = generation(home, tool, candidate.version, candidate.generation)
                            if (dir != active && validGeneration(dir) && dir.identity() == candidate.identity) {
                                if (record.optBoolean("duplicateMigrationOnly") &&
                                    (candidate.version != active.parentFile?.name ||
                                        !legacyDuplicatePackage(dir, active, File(context.filesDir.canonicalFile, "components"),
                                            tool, candidate.version, SharedTools.STORE_GUEST_ROOT))
                                ) return@candidateLoop
                                walkGeneration(dir, delete = true)
                            }
                        }
                    }
                    // A changed selection or replaced root supersedes this verified update.
                    Files.deleteIfExists(entry.toPath())
                }
                0L
            }
        } catch (_: LinuxEnvironmentBusyException) {
            // The last local execution lease release or next app start retries the pending work.
        } catch (failure: Exception) {
            Log.w("ManagedCliStorage", "Managed CLI retirement remains pending", failure)
        }
    }

    private fun queueDirectory(context: Context, distro: LinuxTerminalRuntime): File =
        File(context.noBackupFilesDir.canonicalFile, "cli-retirement-v1/${distro.container}")

    internal fun inactive(home: Home, tool: String, measure: Boolean): List<InactiveGeneration> {
        val protected = protectedGenerations(home, tool) ?: return emptyList()
        val toolDir = File(home.directory, "$DIRECTORY/$tool")
        return toolDir.directDirectories().filter { validSegment(it.name) }.flatMap { version ->
            version.directDirectories().filter { it !in protected && validGeneration(it) }.map { dir ->
                InactiveGeneration(home.environment, home.title, tool, version.name, dir.name,
                    if (measure) walkGeneration(dir, delete = false) else 0L, home.identity, dir.identity())
            }
        }
    }

    private fun activeGeneration(home: Home, tool: String): File? =
        generationForAlias(home, tool, tool)

    private fun protectedGenerations(home: Home, tool: String): Set<File>? {
        val active = activeGeneration(home, tool) ?: return null
        val bin = File(home.directory, ".local/bin")
        if (!bin.isDirectDirectory()) return null
        val launchers = bin.list() ?: return null
        return launchers.mapNotNullTo(mutableSetOf(active)) { name ->
            if (name == tool) null else generationForAlias(home, tool, name)
        }
    }

    private fun generationForAlias(home: Home, tool: String, name: String): File? {
        if (!validSegment(tool)) return null
        val alias = File(home.directory, ".local/bin/$name")
        if (!Files.isSymbolicLink(alias.toPath())) return null
        val linkRaw = runCatching { Files.readSymbolicLink(alias.toPath()).toString() }.getOrNull()
        if (linkRaw != null) {
            val rest = linkRaw.removePrefix("../share/agclio/cli/$tool/")
                .takeIf { it != linkRaw }
                ?: linkRaw.removePrefix("/root/.local/share/agclio/cli/$tool/").takeIf { it != linkRaw }
            if (rest != null) {
                val parts = rest.split('/')
                if (parts.size >= 3 && validSegment(parts[0]) && generationName.matches(parts[1]) &&
                    (parts[2] == "package" || (home.environment == "termux" && parts[2] == "launcher"))
                ) {
                    val direct = File(home.directory, "$DIRECTORY/$tool/${parts[0]}/${parts[1]}")
                    if (validGeneration(direct)) return direct
                }
            }
        }
        val target = SharedCliReuse.resolveInHome(home.directory, ".local/bin/$name", guest = home.environment != "termux")
            ?.takeIf { it.isFile && it.canExecute() } ?: return null
        val toolDir = File(home.directory, "$DIRECTORY/$tool").toPath()
        if (!target.toPath().startsWith(toolDir)) return null
        val relative = toolDir.relativize(target.toPath())
        if (relative.nameCount < 3 || !validSegment(relative.getName(0).toString())) return null
        val dir = toolDir.resolve(relative.subpath(0, 2)).toFile()
        if (!validGeneration(dir)) return null
        return dir.takeIf {
            target.toPath().startsWith(File(dir, "package").toPath()) ||
                home.environment == "termux" && target == File(dir, "launcher")
        }
    }

    private fun generation(home: Home, tool: String, version: String, name: String): File {
        require(validSegment(tool) && validSegment(version) && generationName.matches(name))
        return File(home.directory, "$DIRECTORY/$tool/$version/$name")
    }

    private fun validGeneration(dir: File): Boolean {
        if (!generationName.matches(dir.name) || !dir.isDirectDirectory()) return false
        val payload = File(dir, "package")
        val payloadPath = payload.toPath()
        if (Files.isSymbolicLink(payloadPath)) {
            val link = runCatching { Files.readSymbolicLink(payloadPath).toString() }.getOrNull() ?: return false
            return link.startsWith("${SharedTools.STORE_GUEST_ROOT}/") && !link.split('/').contains("..")
        }
        val marker = File(payload, MARKER).toPath()
        return payload.isDirectDirectory() && Files.isRegularFile(marker, NOFOLLOW_LINKS) &&
            Files.size(marker) in 64L..65L && digest.matches(Files.readString(marker).trim())
    }

    private fun File.isDirectDirectory(): Boolean =
        Files.isDirectory(toPath(), NOFOLLOW_LINKS) && canonicalFile == absoluteFile

    private fun File.directDirectories(): List<File> =
        if (!isDirectDirectory()) emptyList() else listFiles().orEmpty().filter { it.isDirectDirectory() }

    private fun File.identity(): String =
        checkNotNull(Files.readAttributes(toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()).toString()

    private fun validSegment(name: String): Boolean = segment.matches(name) && name != "." && name != ".."

    private fun walkGeneration(directory: File, delete: Boolean): Long {
        val root = directory.toPath()
        val device = Os.lstat(directory.path).st_dev
        val mounts = LinuxSystemStorage.mounts()
        check(mounts.none { File(it).toPath().startsWith(root) }) { "Mounted CLI generation" }
        val marker = root.resolve("package").resolve(MARKER)
        var bytes = 0L
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                check(Os.lstat(dir.toString()).st_dev == device) { "CLI generation crosses a device boundary" }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val stat = Os.lstat(file.toString())
                check(stat.st_dev == device) { "CLI generation crosses a device boundary" }
                if (delete && file != marker) Files.delete(file)
                if (attrs.isRegularFile && stat.st_nlink == 1L) bytes += stat.st_blocks.coerceAtLeast(0L) * 512L
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                // Keep the ownership receipt until the payload has been removed.
                if (delete && dir == marker.parent) Files.delete(marker)
                if (delete) Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        if (delete) {
            // Preserve the version directory if another generation remains.
            try { Files.deleteIfExists(checkNotNull(directory.parentFile).toPath()) }
            catch (_: java.nio.file.DirectoryNotEmptyException) { }
        }
        return bytes
    }
}
