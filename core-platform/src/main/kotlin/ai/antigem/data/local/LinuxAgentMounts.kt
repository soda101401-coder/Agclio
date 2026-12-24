package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CancellationException

private val sharedAgentPathKeys = setOf(
    "DSH_HOME", "CODEX_HOME", "CLAUDE_CONFIG_DIR", "PASEO_HOME", "CODEBUDDY_CONFIG_DIR",
    "OPENCODE_CONFIG", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME",
)

/** Explicit CLI homes survive the later request.environment overlay even if all
 * binds vanished. Never let those launches write into a private rootfs instead.
 * Keep the existing degraded path for plain shells and maintenance commands. */
internal inline fun RuntimeLaunchRequest.resolveLinuxAgentMounts(
    onDegraded: (Exception) -> Unit,
    prepare: () -> List<Pair<String, String>>,
): List<Pair<String, String>> = try {
    prepare()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    val root = AgentPersistentStorage.GUEST_AGENT_DATA
    if (environment.any { (key, value) ->
            key in sharedAgentPathKeys && (value == root || value.startsWith("$root/"))
        }) {
        throw IOException("Shared Agent storage unavailable", failure)
    }
    onDegraded(failure)
    emptyList()
}

// Platform-only preparation: preserve the *whole* native directory before
// mounting a profile's copy. Never let a new volume hide unknown native files.
private val nativeSkillsLock = Any()
private fun skillFileDigest(path: Path): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest()
}
private fun verifyNativeSkills(source: Path, target: Path) {
    Files.walk(source).use { paths -> paths.forEach { entry ->
        val copy = target.resolve(source.relativize(entry))
        when {
            Files.isSymbolicLink(entry) -> check(Files.isSymbolicLink(copy) && Files.readSymbolicLink(entry) == Files.readSymbolicLink(copy))
            Files.isDirectory(entry, NOFOLLOW_LINKS) -> check(Files.isDirectory(copy, NOFOLLOW_LINKS))
            Files.isRegularFile(entry, NOFOLLOW_LINKS) -> check(Files.isRegularFile(copy, NOFOLLOW_LINKS) &&
                Files.size(entry) == Files.size(copy) && skillFileDigest(entry).contentEquals(skillFileDigest(copy)))
            else -> error("Unsupported native skill filesystem entry: ${entry.fileName}")
        }
    } }
}
internal fun prepareProfileAgentsSkills(context: Context, distro: LinuxTerminalRuntime, root: File, profile: String): File? {
    return try {
        synchronized(nativeSkillsLock) {
            val guest = checkNotNull(LinuxRootfsIdentity.resolve(root, "/root"))
            val legacyParent = File(guest, ".agents").toPath()
            val legacy = legacyParent.resolve("skills")
            if (Files.notExists(legacyParent, NOFOLLOW_LINKS)) Files.createDirectory(legacyParent)
            check(Files.isDirectory(legacyParent, NOFOLLOW_LINKS)) { "Native .agents directory is redirected" }
            if (Files.notExists(legacy, NOFOLLOW_LINKS)) Files.createDirectory(legacy)
            check(Files.isDirectory(legacy, NOFOLLOW_LINKS)) { "Native skills directory is redirected" }
            fun directory(owner: String): Path {
                val base = AgentPersistentStorage.hostProfileRoot(context, owner).canonicalFile
                val dir = File(base, "runtime-skills/${distro.container}/agents")
                check(dir.canonicalFile == dir) { "Profile skills directory is redirected" }
                Files.createDirectories(dir.toPath())
                return dir.toPath()
            }
            // Unscoped pre-profile data belongs to default. Other profiles
            // get their own native directory, not a copy of another profile.
            val default = directory(AgentPersistentStorage.DEFAULT_PROFILE)
            FileChannel.open(default.resolve(".prepare.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use {
                    val ready = default.resolve(".ready")
                    val target = default.resolve("skills")
                    if (Files.notExists(ready, NOFOLLOW_LINKS)) {
                        if (Files.notExists(target, NOFOLLOW_LINKS)) {
                            val stage = Files.createTempDirectory(default, ".native-skills-")
                            try {
                                Files.walk(legacy).use { paths -> paths.forEach { entry ->
                                    if (entry != legacy) {
                                        val dst = stage.resolve(legacy.relativize(entry))
                                        when {
                                            Files.isSymbolicLink(entry) -> Files.createSymbolicLink(dst, Files.readSymbolicLink(entry))
                                            Files.isDirectory(entry, NOFOLLOW_LINKS) -> Files.createDirectory(dst)
                                            Files.isRegularFile(entry, NOFOLLOW_LINKS) -> {
                                                Files.copy(entry, dst, NOFOLLOW_LINKS)
                                                Files.setPosixFilePermissions(dst, Files.getPosixFilePermissions(entry, NOFOLLOW_LINKS))
                                            }
                                            else -> error("Unsupported native skill entry: ${entry.fileName}")
                                        }
                                    }
                                } }
                                verifyNativeSkills(legacy, stage)
                                Files.move(stage, target)
                            } finally {
                                // Only our unpublished staging directory; no
                                // user/native paths are removed by migration.
                                if (Files.exists(stage, NOFOLLOW_LINKS)) {
                                    Files.walk(stage).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
                                }
                            }
                        }
                        check(Files.isDirectory(target, NOFOLLOW_LINKS))
                        verifyNativeSkills(legacy, target)
                        Files.createFile(ready)
                    }
                    check(Files.isRegularFile(ready, NOFOLLOW_LINKS) && Files.isDirectory(target, NOFOLLOW_LINKS))
                }
            }
            val selected = directory(profile)
            if (selected != default) {
                FileChannel.open(selected.resolve(".prepare.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                    channel.lock().use {
                        val skills = selected.resolve("skills")
                        val ready = selected.resolve(".ready")
                        if (Files.notExists(skills, NOFOLLOW_LINKS)) Files.createDirectory(skills)
                        check(Files.isDirectory(skills, NOFOLLOW_LINKS))
                        if (Files.notExists(ready, NOFOLLOW_LINKS)) Files.createFile(ready)
                        check(Files.isRegularFile(ready, NOFOLLOW_LINKS))
                    }
                }
            }
            selected.resolve("skills").toFile()
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) {
        android.util.Log.w("LinuxEnvironmentManager", "Native skills volume not mounted; original native skills preserved", failure)
        null
    }
}

internal fun RuntimeLaunchRequest.linuxAgentMounts(
    context: Context, distro: LinuxTerminalRuntime, root: File, activeProfile: String,
): List<Pair<String, String>> = resolveLinuxAgentMounts(
    onDegraded = { android.util.Log.w("LinuxEnvironmentManager", "Persistent agent volume setup degraded", it) },
) {
    val (dataRoot, cacheRoot) = AgentPersistentStorage.prepareForLinuxLaunch(context, distro, activeProfile)
    val agyGemini = AgentPersistentStorage.hostAgyGeminiDir(context, activeProfile)
    val qwenDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.QWEN, activeProfile)
    val kimiDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.KIMI, activeProfile)
    val sharedMemoryRoot = AgentPersistentStorage.hostMemoryRoot(context, activeProfile)
    val agentsSkills = prepareProfileAgentsSkills(context, distro, root, activeProfile)
    // Ensure /root/.{gemini,qwen,kimi} and /root/.agclio/memory mountpoints exist before bind-mounting.
    LinuxRootfsIdentity.resolve(root, "/root")?.let { guestRootHome ->
        for (dotDir in listOf(".gemini", ".qwen", ".kimi", ".agclio", ".agclio/memory")) {
            val mountPoint = File(guestRootHome, dotDir)
            if (Files.notExists(mountPoint.toPath(), NOFOLLOW_LINKS)) mountPoint.mkdirs()
        }
    }
    listOf(
        dataRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_DATA,
        cacheRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_CACHE,
        agyGemini.absolutePath to "/root/.gemini",
        qwenDir.absolutePath to "/root/.qwen",
        kimiDir.absolutePath to "/root/.kimi",
        sharedMemoryRoot.absolutePath to "/root/.agclio/memory",
    ) + listOfNotNull(agentsSkills?.absolutePath?.let { it to "/root/.agents/skills" })
}

internal fun linuxAgentEnvironment(activeProfile: String): Map<String, String> {
    val profileRoot = "${AgentPersistentStorage.GUEST_AGENT_DATA}/profiles/$activeProfile"
    return mapOf(
        "XDG_CONFIG_HOME" to "$profileRoot/xdg/config",
        "XDG_DATA_HOME" to "$profileRoot/xdg/data",
        "XDG_STATE_HOME" to "$profileRoot/xdg/state",
        "XDG_CACHE_HOME" to AgentPersistentStorage.GUEST_AGENT_CACHE,
        "CODEX_HOME" to "$profileRoot/codex",
        "CLAUDE_CONFIG_DIR" to "$profileRoot/claude",
        "DSH_HOME" to "$profileRoot/dsh",
        "PASEO_HOME" to "$profileRoot/paseo",
        "CODEBUDDY_CONFIG_DIR" to "$profileRoot/codebuddy",
        "GH_CONFIG_DIR" to "$profileRoot/xdg/config/gh",
        "GIT_CONFIG_GLOBAL" to "$profileRoot/xdg/config/git/config",
    )
}
