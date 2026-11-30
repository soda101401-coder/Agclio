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
    private const val KEY_BRIDGE_LAST_UPDATE_TIME = "bridge_last_update_time"
    private const val KEY_BRIDGE_CACHED_SHA256 = "bridge_cached_sha256"
    private const val KEY_BRIDGE_CACHED_SIZE = "bridge_cached_size"
    private const val KEY_BRIDGE_CACHED_MTIME = "bridge_cached_mtime"
    private const val BRIDGE_SHA256_ASSET = "agy_ide_bridge.sha256"
    private val HELPER_SCRIPT_ASSETS = listOf(
        "backup_bootstrap",
        "backup_chats",
        "restore_chats",
        "backup_projects",
        "restore_projects",
        "git_clone",
        "paseo-team",
    )
    @Volatile
    private var cachedExpectedBridgeSha256: String? = null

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
            check(File("/proc").listFiles() != null) { "Cannot inspect local process ownership" }
            for (entry in AppRuntimeProcesses.list()) {
                val exe = "/proc/${entry.pid}/exe"
                val observed = runCatching { android.system.Os.stat(exe) }.getOrNull()
                check(observed == null || observed.st_dev != inode.st_dev || observed.st_ino != inode.st_ino) {
                    "旧 Bridge 仍在运行，请先停止后再升级。"
                }
                // Deleted executable inodes and replaced copies may not match
                // the installed file. Do not infer absence from stat failure.
                val target = runCatching { android.system.Os.readlink(exe) }.getOrNull()
                val argv0 = entry.title()?.substringBefore('\u0000')
                check(target?.substringBefore(" (deleted)") != file.absolutePath &&
                    argv0?.let { it == relative || it.substringAfterLast('/') == "agy_ide_bridge" } != true) {
                    "发现尚未退役的旧 Bridge 进程。"
                }
            }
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
        Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            context.assets.list("bin")?.let { BRIDGE_ASSET !in it } == true
    } catch (_: Exception) { false }

    /** The IDE bridge is shipped xz-compressed (see compressAgyIdeBridge in app/build.gradle.kts). */
    private const val BRIDGE_ASSET = "agy_ide_bridge.xz"

    /** Opens assets/bin/[assetName], decompressing it on the fly when it is an .xz file. */
    private fun openBinAsset(context: Context, assetName: String): java.io.InputStream {
        val raw = context.assets.open("bin/$assetName")
        return if (assetName.endsWith(".xz")) org.tukaani.xz.XZInputStream(java.io.BufferedInputStream(raw, 64 * 1024)) else raw
    }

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
        val script = context.assets.open("bin/$scriptName").bufferedReader().use { it.readText() }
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

    private fun resolveExpectedBridgeSha256(context: Context): String? {
        cachedExpectedBridgeSha256?.let { return it }
        val fromAsset = runCatching {
            context.assets.open("bin/$BRIDGE_SHA256_ASSET").bufferedReader().use { it.readText().trim().lowercase() }
        }.getOrNull()?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        val resolved = fromAsset ?: runCatching {
            openBinAsset(context, BRIDGE_ASSET).use { computeSha256(it) }
        }.getOrNull()
        if (resolved != null) {
            cachedExpectedBridgeSha256 = resolved
        }
        return resolved
    }

    /**
     * Unpacks the APK's authoritative IDE bridge (and helper scripts) on demand using SHA-256 verification and atomic
     * replacement. Returns `true` if `usr/bin/agy_ide_bridge` was newly written or updated, `false` if already identical.
     */
    private val bridgeUnpackLock = Any()

    /** Use the verified APK bridge as a local installer without initializing Termux. */
    internal fun componentCommandBinary(context: Context): File = synchronized(bridgeUnpackLock) {
        check(hasPackagedBridge(context)) { "Current APK does not ship a Go bridge" }
        val sha = resolveExpectedBridgeSha256(context) ?: throw IOException("Bridge digest unavailable")
        val existing = File(LocalEnvironmentManager.getBinDir(context), "agy_ide_bridge")
        if (existing.canExecute() && isFileMatchingSha256(existing, sha)) return@synchronized existing
        val target = File(context.filesDir, "component-runtime/agy_ide_bridge")
        syncFileIfDifferent(target, sha, executable = true) { openBinAsset(context, BRIDGE_ASSET) }
        target
    }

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

    internal fun ensureBridgeBinary(context: Context): Boolean = synchronized(bridgeUnpackLock) {
        check(hasPackagedBridge(context)) { "Current APK does not ship a Go bridge" }
        unpackBridgeIfNeeded(context)
    }

    private fun unpackBridgeIfNeeded(context: Context): Boolean {
        val binDir = LocalEnvironmentManager.getBinDir(context)
        val bridgeFile = File(binDir, "agy_ide_bridge")
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val expectedBridgeSha = resolveExpectedBridgeSha256(context)
        var bridgeUpdated = false

        try {
            if (!binDir.exists()) {
                binDir.mkdirs()
            }
            if (expectedBridgeSha != null) {
                val cachedSha = prefs.getString(KEY_BRIDGE_CACHED_SHA256, null)
                val cachedSize = prefs.getLong(KEY_BRIDGE_CACHED_SIZE, -1L)
                val cachedMtime = prefs.getLong(KEY_BRIDGE_CACHED_MTIME, -1L)
                val fastMatch = bridgeFile.isFile &&
                    !isSymlink(bridgeFile) &&
                    bridgeFile.canExecute() &&
                    cachedSha == expectedBridgeSha &&
                    cachedSize > 0L &&
                    bridgeFile.length() == cachedSize &&
                    bridgeFile.lastModified() == cachedMtime

                if (!fastMatch) {
                    bridgeUpdated = syncFileIfDifferent(
                        targetFile = bridgeFile,
                        expectedSha256 = expectedBridgeSha,
                        executable = true
                    ) { openBinAsset(context, BRIDGE_ASSET) }
                    prefs.edit()
                        .putString(KEY_BRIDGE_CACHED_SHA256, expectedBridgeSha)
                        .putLong(KEY_BRIDGE_CACHED_SIZE, bridgeFile.length())
                        .putLong(KEY_BRIDGE_CACHED_MTIME, bridgeFile.lastModified())
                        .apply()
                }
            } else if (!bridgeFile.exists()) {
                bridgeUpdated = atomicReplaceFromStream(bridgeFile, expectedSha256 = null, executable = true) {
                    openBinAsset(context, BRIDGE_ASSET)
                }
            }

            ensureBundledHelpers(context)

            if (bridgeUpdated) {
                val packageInfo = runCatching {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        android.content.pm.PackageManager.PackageInfoFlags.of(0)
                    )
                }.getOrNull()
                val currentAppUpdateTime = packageInfo?.lastUpdateTime ?: 0L
                if (currentAppUpdateTime > 0L) {
                    prefs.edit().putLong(KEY_BRIDGE_LAST_UPDATE_TIME, currentAppUpdateTime).apply()
                }
                Log.d(TAG, "[ServerManager] Synced authoritative agy_ide_bridge (${expectedBridgeSha?.take(12) ?: "unknown"}) to ${binDir.absolutePath}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "[ServerManager] Failed to sync authoritative bridge assets in ${binDir.absolutePath}", e)
        }
        return bridgeUpdated
    }
}
