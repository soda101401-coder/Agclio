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
    suspend fun agyConfigHome(context: Context, runtime: RuntimeEnvironment, profile: String): JSONObject {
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
            val source = AgentPersistentStorage.hostAgyGeminiDir(app, profile).canonicalFile
            check(mounts.singleOrNull { it.second == "/root/.gemini" }?.first?.let { File(it).canonicalFile } == source)
            // A planned shared HOME is usable only if the corresponding guest
            // mount point really exists and is not redirected.
            val guest = checkNotNull(LinuxRootfsIdentity.resolve(root, "/root"))
            val mountPoint = File(guest, ".gemini")
            identity(mountPoint)
            val volume = identity(source)
            check(current() && LinuxMaintenanceTransaction.environmentIdentity(app, linux.distro) == install)
            JSONObject().put("scope", "agyConfigHome").put("profile", profile)
                .put("installIdentity", install).put("volumeIdentity", volume)
        }
    }
}
