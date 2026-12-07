package ai.antigem.data.agent.acp

import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import android.content.Context
import android.system.Os
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * Reuses an existing valid AGY OAuth token across local runtimes (Termux / independent Linux)
 * or from the same runtime's AGY Hub store into the target runtime's AGY CLI/ACP store.
 *
 * Each runtime keeps its own private copy (0600) rather than sharing a single file,
 * so OAuth refresh or logout in one environment never corrupts another.
 */
internal object AgyAcpCredentialReuse {
    private const val CLI_RELATIVE = ".gemini/antigravity-cli/antigravity-oauth-token"
    private const val HUB_RELATIVE = ".gemini/jetski-standalone-oauth-token"
    private const val MAX_TOKEN_BYTES = 256 * 1024

    fun reuseIfMissing(context: Context, target: RuntimeEnvironment): Boolean =
        reuse(context, target, forceReplace = false)

    fun reuseDifferent(context: Context, target: RuntimeEnvironment): Boolean =
        reuse(context, target, forceReplace = true)

    private fun reuse(context: Context, target: RuntimeEnvironment, forceReplace: Boolean): Boolean {
        val targetHome = localHomeDir(context, target) ?: return false
        val otherHomes = otherLocalHomeDirs(context, target)
        return reuseBetweenHomes(targetHome, otherHomes, forceReplace)
    }

    internal fun reuseBetweenHomes(
        targetHome: File,
        otherHomes: List<File>,
        forceReplace: Boolean,
    ): Boolean {
        if (!targetHome.isDirectory) return false
        val targetFile = File(targetHome, CLI_RELATIVE)
        val existingBytes = readValidToken(targetFile)
        if (!forceReplace && existingBytes != null) return false

        val candidates = buildList {
            // 1. Prefer the same runtime's AGY Hub token first.
            add(File(targetHome, HUB_RELATIVE))
            // 2. Then check other local runtimes' CLI & Hub tokens, newest first.
            val others = otherHomes.flatMap { home ->
                listOf(File(home, CLI_RELATIVE), File(home, HUB_RELATIVE))
            }.filter { it.isFile }.sortedByDescending { it.lastModified() }
            addAll(others)
        }

        for (candidate in candidates) {
            val bytes = readValidToken(candidate) ?: continue
            if (existingBytes != null && bytes.contentEquals(existingBytes)) continue
            if (writePrivateFile(targetFile, bytes)) return true
        }
        return false
    }

    private fun localHomeDir(context: Context, runtime: RuntimeEnvironment): File? {
        val distro = RuntimeEnvironments.independentDistro(runtime)
        if (distro != null) {
            if (!LinuxEnvironmentManager.installed(context, distro)) return null
            val root = LinuxEnvironmentManager.rootfs(context, distro)
            return File(root, "root").takeIf { it.isDirectory }
        }
        if (runtime is RuntimeEnvironment.Termux) {
            return File(context.filesDir, "home").takeIf { it.isDirectory }
        }
        return null
    }

    private fun otherLocalHomeDirs(context: Context, target: RuntimeEnvironment): List<File> {
        val targetDistro = RuntimeEnvironments.independentDistro(target)
        return buildList {
            if (target !is RuntimeEnvironment.Termux) {
                File(context.filesDir, "home").takeIf { it.isDirectory }?.let(::add)
            }
            for (distro in LinuxTerminalRuntime.entries) {
                if (distro == targetDistro) continue
                if (!LinuxEnvironmentManager.installed(context, distro)) continue
                File(LinuxEnvironmentManager.rootfs(context, distro), "root")
                    .takeIf { it.isDirectory }?.let(::add)
            }
        }
    }

    private fun readValidToken(file: File): ByteArray? = runCatching {
        val path = file.toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        val size = Files.size(path)
        if (size <= 0L || size > MAX_TOKEN_BYTES) return null
        val bytes = Files.readAllBytes(path)
        val obj = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: return null
        if (!obj.containsKey("token")) return null
        bytes
    }.getOrNull()

    private fun writePrivateFile(target: File, bytes: ByteArray): Boolean = runCatching {
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        runCatching { Os.chmod(parent.absolutePath, 448) } // 0700
        val tmp = File.createTempFile(".agy-oauth-", ".tmp", parent)
        try {
            tmp.writeBytes(bytes)
            runCatching { Os.chmod(tmp.absolutePath, 384) } // 0600
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                runCatching { Os.chmod(target.absolutePath, 384) } // 0600
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        true
    }.getOrDefault(false)
}
