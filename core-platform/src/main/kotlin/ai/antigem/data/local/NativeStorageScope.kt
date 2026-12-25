package ai.antigem.data.local

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Android-only mount preparation. Native configuration contents and operations
 * are deliberately not part of this contract. */
object NativeStorageScope {
    suspend fun agyNativeConfig(
        context: Context, runtime: RuntimeEnvironment, profile: String,
        base: String, workspace: String?, cache: Boolean,
    ): JSONObject {
        val linux = runtime as? RuntimeEnvironment.IndependentLinux ?: error("Linux storage required")
        val app = context.applicationContext
        fun current() = AgentPersistentStorage.configuredProfile(app) == profile &&
            RuntimeEnvironments.current(app).identity == runtime.identity &&
            runtime.isInstalled && runtime.supportsStdio
        fun identity(file: File): String {
            check(file.canonicalFile == file.absoluteFile && Files.isDirectory(file.toPath(), NOFOLLOW_LINKS))
            return Os.lstat(file.absolutePath).let { "${it.st_dev}:${it.st_ino}" }
        }
        check(current())
        return RuntimeEnvironments.withUse(runtime) {
            check(current())
            val install = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(app, linux.distro))
            val root = LinuxEnvironmentManager.rootfs(app, linux.distro)
            val request = RuntimeLaunchRequest(listOf("/bin/sh"), environment = mapOf(
                "XDG_CONFIG_HOME" to AgentPersistentStorage.guestXdgConfigDir(app, runtime, profile)),
                storageProfile = profile)
            val mounts = request.linuxAgentMounts(app, linux.distro, root, profile)
            val canonicalFiles = app.filesDir.canonicalFile
            val profileRoot = File(canonicalFiles, "agent-data/profiles/$profile")
            val guest = checkNotNull(LinuxRootfsIdentity.resolve(root, "/root"))
            check(guest.canonicalFile == File(root.canonicalFile, "root"))
            fun mountPoint(target: String) {
                // Some Linux executors provide virtual bind destinations. A
                // missing placeholder is fine, a redirected existing one is not.
                var dir = root.canonicalFile
                for (part in target.trimStart('/').split('/')) {
                    dir = File(dir, part)
                    if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) return
                    identity(dir)
                }
            }
            fun mounted(source: File, target: String): File {
                check(mounts.singleOrNull { it.second == target }?.first?.let { File(it).canonicalFile } == source.canonicalFile)
                mountPoint(target)
                return source
            }
            val sources = JSONObject()
            for (volume in listOfNotNull(base, "gemini".takeIf { cache }).distinct()) {
                val source = when (volume) {
                    "home" -> guest
                    "gemini" -> mounted(File(profileRoot, "agy-home/.gemini"), "/root/.gemini")
                    "agentSkills" -> mounted(File(profileRoot,"runtime-skills/${linux.distro.container}/agents/skills"),"/root/.agents/skills")
                    "dsh", "codex", "claude", "xdgConfig" -> {
                        mounted(File(canonicalFiles,"agent-data"),AgentPersistentStorage.GUEST_AGENT_DATA)
                        val suffix = if (volume == "xdgConfig") "xdg/config" else volume
                        File(profileRoot,suffix)
                    }
                    "workspace" -> {
                        val path = checkNotNull(workspace)
                        val prefix = LinuxEnvironmentManager.GUEST_PROJECTS
                        check(path == prefix || path.startsWith("$prefix/"))
                        check(path.none(Char::isISOControl) && path.split('/').none { it == ".." || it == "." })
                        val projects = File(canonicalFiles,"home/projects")
                        val physical = File(projects,path.removePrefix(prefix).trimStart('/'))
                        check(physical.canonicalFile == physical.absoluteFile)
                        // Match the normal Android runtime's built-in shared projects mount,
                        // not an arbitrary supplied host path.
                        check(LocalEnvironmentManager.getProjectsDir(app).canonicalFile == projects)
                        mountPoint(prefix)
                        physical
                    }
                    else -> error("Unknown native storage volume")
                }
                sources.put(volume,identity(source))
            }
            check(current() && LinuxMaintenanceTransaction.environmentIdentity(app, linux.distro) == install)
            JSONObject().put("scope", "agyNativeConfig").put("profile", profile)
                .put("installIdentity", install).put("volumes",sources)
                .put("workspace",workspace ?: JSONObject.NULL)
        }
    }
}
