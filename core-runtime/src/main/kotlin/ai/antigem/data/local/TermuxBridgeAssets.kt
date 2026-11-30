package ai.antigem.data.local

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

internal object TermuxBridgeAssets {
    private const val TAG = "TermuxBridgeAssets"

    private const val PREFS_NAME = "local_server_prefs"
    private const val KEY_BRIDGE_CACHED_SHA256 = "bridge_cached_sha256"
    private val HELPER_SCRIPT_ASSETS = listOf(
        "backup_bootstrap",
        "backup_chats",
        "restore_chats",
        "backup_projects",
        "restore_projects",
        "paseo-team",
    )

    fun isAvailable(context: Context): Boolean {
        val binBridge = File(LocalEnvironmentManager.getBinDir(context), "agy_ide_bridge")
        if (binBridge.exists()) return true
        return try {
            context.assets.list("bin")?.contains(BRIDGE_ASSET) == true
        } catch (_: Exception) {
            false
        }
    }

    /** Only the current APK can authorize a compatibility executable launch. */
    internal fun hasPackagedBridge(context: Context): Boolean =
        runCatching { context.assets.list("bin")?.contains(BRIDGE_ASSET) == true }.getOrDefault(false)

    internal fun packagedBridgeAbsent(context: Context): Boolean =
        runCatching { context.assets.list("bin")?.let { BRIDGE_ASSET !in it } == true }.getOrDefault(false)

    /**
     * Remove only a previously verified app-installed binary, not arbitrary
     * user executables. Caller serializes with local service start/stop and
     * verifies the old compatibility port is free. Unknown ownership fails
     * closed; the existing Go installation is never silently relaunched.
     */
    internal fun retireVerifiedUnpackedBridge(context: Context) = synchronized(bridgeUnpackLock) {
        check(packagedBridgeAbsent(context)) { "Cannot retire an APK-packaged compatibility bridge" }
        val root = context.filesDir.canonicalFile
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val digest = prefs.getString(KEY_BRIDGE_CACHED_SHA256, null)
        check(LegacyBridgeRetirement.processesAbsent(context)) { "旧 Bridge 进程尚未确认退出。" }
        for (relative in listOf("usr/bin/agy_ide_bridge", "component-runtime/agy_ide_bridge")) {
            val file = File(root, relative)
            val path = file.toPath()
            if (Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            check(file.canonicalFile == file && digest != null &&
                digest.matches(Regex("[a-f0-9]{64}")) && isFileMatchingSha256(file, digest)) {
                "无法确认旧 Bridge 文件来源，已保留：$relative"
            }
            val inode = android.system.Os.lstat(file.absolutePath)
            check(android.system.OsConstants.S_ISREG(inode.st_mode) &&
                inode.st_uid == AppRuntimeProcesses.ownerUid && inode.st_nlink == 1L) {
                "旧 Bridge 文件所有权或链接状态不明：$relative"
            }
            check(LegacyBridgeRetirement.processesAbsent(context)) { "旧 Bridge 进程尚未确认退出。" }
            val current = android.system.Os.lstat(file.absolutePath)
            check(current.st_dev == inode.st_dev && current.st_ino == inode.st_ino &&
                isFileMatchingSha256(file, digest)) { "旧 Bridge 文件在核查过程中发生变化。" }
            Files.delete(path)
        }
    }

    /** Absence, not a failed asset lookup, is needed for standalone native services.
     * An installed bridge (including an unreadable or redirected inode) is not absent. */
    internal fun definitelyAbsent(context: Context): Boolean = try {
        val path = File(LocalEnvironmentManager.getBinDir(context), "agy_ide_bridge").toPath()
        val component = File(context.filesDir, "component-runtime/agy_ide_bridge").toPath()
        Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            Files.notExists(component, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            packagedBridgeAbsent(context)
    } catch (_: Exception) { false }

    /** Name retained solely for upgrade ownership checks. */
    private const val BRIDGE_ASSET = "agy_ide_bridge.xz"

    internal fun computeSha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun computeSha256(file: File): String = file.inputStream().use { computeSha256(it) }

    private fun isSymlink(file: File): Boolean = runCatching {
        Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    private fun applyFilePermissions(file: File, executable: Boolean) {
        val perms = if (executable) "rwxr-xr-x" else "rw-r--r--"
        val applied = runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(perms))
        }.isSuccess
        if (!applied) {
            file.setExecutable(executable, false)
            file.setReadable(true, false)
            file.setWritable(true, true)
        }
    }

    internal fun isFileMatchingSha256(file: File, expectedSha256: String): Boolean {
        if (!file.isFile || isSymlink(file) || file.length() <= 0L) return false
        return runCatching { computeSha256(file).equals(expectedSha256, ignoreCase = true) }.getOrDefault(false)
    }

    /**
     * Writes [openStream] into a unique sibling temp file, verifies [expectedSha256] when provided, fsyncs, sets
     * permissions, and atomically replaces [targetFile] via NIO `ATOMIC_MOVE` (POSIX `rename(2)`) without ever
     * deleting [targetFile] first. Works identically on Android (API 26+) and in JVM unit tests.
     */
    internal fun atomicReplaceFromStream(
        targetFile: File,
        expectedSha256: String? = null,
        executable: Boolean = true,
        openStream: () -> InputStream
    ): Boolean {
        val parentDir = targetFile.parentFile ?: throw IOException("Missing parent directory for ${targetFile.absolutePath}")
        if (!parentDir.exists()) parentDir.mkdirs()
        val tempFile = File(parentDir, ".${targetFile.name}.tmp.${System.nanoTime()}")
        var renamed = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            openStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        digest.update(buf, 0, read)
                        output.write(buf, 0, read)
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256, ignoreCase = true)) {
                throw IOException("SHA-256 mismatch for ${targetFile.name}: expected $expectedSha256, got $actualSha")
            }
            applyFilePermissions(tempFile, executable)
            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            renamed = true
            return true
        } finally {
            if (!renamed && tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    /**
     * Ensures [targetFile] matches [expectedSha256]. Returns `true` if the file was written/replaced, `false` if it
     * already had identical content (avoiding redundant overwrites).
     */
    internal fun syncFileIfDifferent(
        targetFile: File,
        expectedSha256: String,
        executable: Boolean = true,
        openStream: () -> InputStream
    ): Boolean {
        if (isFileMatchingSha256(targetFile, expectedSha256)) {
            if (executable && !targetFile.canExecute()) {
                applyFilePermissions(targetFile, executable = true)
            }
            return false
        }
        return atomicReplaceFromStream(targetFile, expectedSha256, executable, openStream)
    }

    private fun ensureBundledHelperScript(context: Context, scriptName: String): File = synchronized(bridgeUnpackLock) {
        require(scriptName in HELPER_SCRIPT_ASSETS) { "Unknown bundled helper script: $scriptName" }
        val target = File(LocalEnvironmentManager.getBinDir(context), scriptName)
        val command = when (scriptName) {
            "backup_bootstrap" -> "bootstrap-backup"
            "backup_projects" -> "project-backup"
            "restore_projects" -> "project-restore"
            "backup_chats" -> "chat-backup"
            "restore_chats" -> "chat-restore"
            else -> null
        }
        val script = if (command != null) {
            val executable = RustLocalBridge.componentExecutable(context).absolutePath.replace("'", "'\\''")
            "#!/usr/bin/env bash\nexec '$executable' $command \"\$@\"\n"
        } else context.assets.open("bin/$scriptName").bufferedReader().use { it.readText() }
        val bash = File(target.parentFile, "bash").absolutePath
        val bytes = if (script.startsWith("#!/usr/bin/env bash\n")) {
            ("#!$bash\n" + script.substringAfter('\n')).toByteArray()
        } else {
            script.toByteArray()
        }
        val sha = computeSha256(bytes.inputStream())
        syncFileIfDifferent(target, sha, executable = true) { bytes.inputStream() }
        target
    }

    /** A direct backup/restore action may precede the first terminal launch
     * after an APK upgrade. Refresh only its bundled helper, never arbitrary
     * user scripts or an executable from the previous APK. */
    internal fun prepareBundledHelper(context: Context, scriptName: String): File? =
        if (scriptName in HELPER_SCRIPT_ASSETS) ensureBundledHelperScript(context, scriptName) else null

    /** Environment-owned scripts are installed independently of the legacy Bridge binary. */
    internal fun ensureBundledHelpers(context: Context) {
        for (scriptName in HELPER_SCRIPT_ASSETS) {
            try {
                ensureBundledHelperScript(context, scriptName)
            } catch (e: Exception) {
                Log.w(TAG, "$scriptName asset not extracted", e)
            }
        }
    }

    private val bridgeUnpackLock = Any()

    /** The old APK installation receipt, not the new asset, identifies an upgrade candidate. */
    internal fun verifiedInstalledBridge(context: Context): File? = synchronized(bridgeUnpackLock) {
        val target = File(context.filesDir.canonicalFile, "usr/bin/agy_ide_bridge")
        val sha = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BRIDGE_CACHED_SHA256, null)
            ?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
            ?: return@synchronized null
        target.takeIf { it.canonicalFile == it && isFileMatchingSha256(it, sha) &&
            android.system.Os.lstat(it.absolutePath).st_uid == AppRuntimeProcesses.ownerUid }
    }
}
