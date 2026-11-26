package ai.antigem.data.local

import android.content.Context
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.chroot.ChrootManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

sealed class LocalServerStatus {
    object Idle : LocalServerStatus()
    object Starting : LocalServerStatus()
    data class Running(val startTimeMs: Long = System.currentTimeMillis()) : LocalServerStatus()
    object Stopping : LocalServerStatus()
    data class Stopped(val exitCode: Int? = null, val stopTimeMs: Long = System.currentTimeMillis()) :
        LocalServerStatus()

    data class Error(val message: String) : LocalServerStatus()
}

object LocalServerManager {

    private const val TAG = "LocalServerManager"

    private val _status = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val status: StateFlow<LocalServerStatus> = _status.asStateFlow()

    /** The SSH-managed remote server reports through the same status flow, so the existing UI needs no change. */
    fun publishRemoteStatus(status: LocalServerStatus) {
        _status.value = status
    }

    private val _serverSession = MutableStateFlow<LocalPtySession?>(null)
    val serverSession: StateFlow<LocalPtySession?> = _serverSession.asStateFlow()

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var exitObserverJob: Job? = null
    private var activeJob: Job? = null

    // Track whether auto-start has already run during the lifetime of this app process
    private var hasInitialAutoStarted = false

    private const val PREFS_NAME = "local_server_prefs"
    private const val KEY_BRIDGE_LAST_UPDATE_TIME = "bridge_last_update_time"
    private const val KEY_BRIDGE_CACHED_SHA256 = "bridge_cached_sha256"
    private const val KEY_BRIDGE_CACHED_SIZE = "bridge_cached_size"
    private const val KEY_BRIDGE_CACHED_MTIME = "bridge_cached_mtime"
    /** The command the Ubuntu chroot's bridge was last started with (a running one is reused only with the same). */
    private const val KEY_CHROOT_BRIDGE_COMMAND = "chroot_bridge_command"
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

    fun hasServerScript(context: Context): Boolean {
        // the chroot gets this app's Linux bridge at every start (ChrootManager.start)
        if (ChrootManager.isActive(context)) return true
        val binBridge = File(LocalEnvironmentManager.getBinDir(context), "agy_ide_bridge")
        if (binBridge.exists()) return true
        return try {
            context.assets.list("bin")?.contains(BRIDGE_ASSET) == true
        } catch (_: Exception) {
            false
        }
    }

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

    fun ensureBundledHelperScript(context: Context, scriptName: String): File = synchronized(bridgeUnpackLock) {
        require(scriptName in HELPER_SCRIPT_ASSETS) { "Unknown bundled helper script: $scriptName" }
        val target = File(LocalEnvironmentManager.getBinDir(context), scriptName)
        val bytes = context.assets.open("bin/$scriptName").use { it.readBytes() }
        val sha = computeSha256(bytes.inputStream())
        syncFileIfDifferent(target, sha, executable = true) { bytes.inputStream() }
        target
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
     * Also called by TermuxRelocation: the bridge holds the fast .deb relocator (`antigem-relocate-debs/1`) its hooks run.
     */
    private val bridgeUnpackLock = Any()

    internal fun ensureBridgeBinary(context: Context): Boolean = synchronized(bridgeUnpackLock) { unpackBridgeIfNeeded(context) }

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

            for (scriptName in HELPER_SCRIPT_ASSETS) {
                try {
                    ensureBundledHelperScript(context, scriptName)
                } catch (e: Exception) {
                    Log.w(TAG, "$scriptName asset not extracted", e)
                }
            }

            if (bridgeUpdated) {
                saveBridgeToDownloads(context)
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

    /**
     * Copies agy_ide_bridge executable to the device's public Download folder.
     */
    fun saveBridgeToDownloads(context: Context): File? {
        return try {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadDir.exists()) downloadDir.mkdirs()
            val destFile = File(downloadDir, "agy_ide_bridge")
            val binDir = LocalEnvironmentManager.getBinDir(context)
            val bridgeFile = File(binDir, "agy_ide_bridge")

            if (bridgeFile.exists() && bridgeFile.length() > 0) {
                bridgeFile.copyTo(destFile, overwrite = true)
            } else {
                openBinAsset(context, BRIDGE_ASSET).use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            destFile.setExecutable(true, false)
            destFile.setReadable(true, false)
            Log.d(TAG, "[ServerManager] agy_ide_bridge saved to Downloads: ${destFile.absolutePath}")
            destFile
        } catch (e: Exception) {
            Log.e(TAG, "[ServerManager] Failed to save agy_ide_bridge to Downloads", e)
            null
        }
    }

    private fun resolveServerCommand(context: Context): String? {
        val authPrefs = AuthPreferences.getInstance(context)
        // the chroot is a plain Linux system with its own agent paths (Where agents run → Agent paths); blank = where
        // each agent's own installer puts it in the chroot's home
        val isChroot = ChrootManager.isActive(context)
        val bridgeCmd = if (isChroot) {
            authPrefs.getChrootBridgeBinSync().trim().ifBlank { ChrootManager.BRIDGE_IN_CHROOT }
        } else {
            authPrefs.getAgyBridgeBinaryPathSync().trim().ifBlank { AuthPreferences.DEFAULT_BRIDGE_BINARY_PATH }
        }
        val agyCmd = if (isChroot) authPrefs.getChrootAgyBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_AGY_BIN }
            else authPrefs.getAgyBinaryPathSync().trim().ifBlank { AuthPreferences.DEFAULT_AGY_BINARY_PATH }

        val token = authPrefs.getSecurityTokenSync()
        val bridgePort = try {
            java.net.URI(AuthPreferences.currentBridgeHttpUrl).port.takeIf { it > 0 } ?: ai.antigem.data.preferences.AppBuildConfig.bridgePort
        } catch (_: Exception) {
            ai.antigem.data.preferences.AppBuildConfig.bridgePort
        }
        val hubPort = try {
            java.net.URI(AuthPreferences.currentHubUrl).port.takeIf { it > 0 } ?: ai.antigem.data.preferences.AppBuildConfig.hubPort
        } catch (_: Exception) {
            ai.antigem.data.preferences.AppBuildConfig.hubPort
        }
        val tzOffset = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000

        val binParam = if (agyCmd.isNotBlank()) {
            " --bin \"$agyCmd\""
        } else {
            ""
        }
        val claudeCmd = if (isChroot) authPrefs.getChrootClaudeBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_CLAUDE_BIN }
            else authPrefs.getClaudeBinaryPathSync().trim()
        val claudeBinParam = if (claudeCmd.isNotBlank() && ai.antigem.domain.model.AgentKind.CLAUDE in ai.antigem.data.agent.AgentPreferences.enabledSync(context)) {
            " --claude-bin \"$claudeCmd\""
        } else {
            ""
        }

        val openCodeCmd = if (isChroot) authPrefs.getChrootOpenCodeBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_OPENCODE_BIN }
            else authPrefs.getOpenCodeBinaryPathSync().trim()
        val openCodeBinParam = if (openCodeCmd.isNotBlank() && ai.antigem.domain.model.AgentKind.OPENCODE in ai.antigem.data.agent.AgentPreferences.enabledSync(context)) {
            " --opencode-bin \"$openCodeCmd\""
        } else {
            ""
        }

        val codexCmd = if (isChroot) authPrefs.getChrootCodexBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_CODEX_BIN }
            else authPrefs.getCodexBinaryPathSync().trim()
        val codexBinParam = if (codexCmd.isNotBlank() && ai.antigem.domain.model.AgentKind.CODEX in ai.antigem.data.agent.AgentPreferences.enabledSync(context)) {
            " --codex-bin \"$codexCmd\""
        } else {
            ""
        }

        // agents switched off in the app never run (no AGY hub / no Claude Code endpoints)
        val agentFlags = ai.antigem.data.agent.AgentPreferences.bridgeFlags(context)

        return "$bridgeCmd -f --token $token -p $bridgePort --hub-port $hubPort --tz-offset $tzOffset$binParam$claudeBinParam$openCodeBinParam$codexBinParam$agentFlags"
    }

    /**
     * Clear terminal transcript logs upon user request
     */
    fun clearLogs() {
        val session = _serverSession.value ?: return
        try {
            session.terminalSession.emulator?.screen?.clearTranscript()
            session.terminalSession.emulator?.reset()
            session.notifyTextChanged()
        } catch (_: Exception) {
        }
    }

    /**
     * Immediate force kill for service notification exit (closes session and finishes processes)
     */
    fun forceKillAll() {
        if (AuthPreferences.currentRemoteMode) {
            // Leaving the app must not stop the server: only drop the SSH connection and its forwards
            RuntimeBridgeHooks.remoteDisconnect()
            return
        }
        exitObserverJob?.cancel()
        exitObserverJob = null
        activeJob?.cancel()
        activeJob = null

        val session = _serverSession.value
        if (session != null) {
            try {
                // in the chroot this session only follows the bridge's log (the bridge runs detached)
                if (!chrootBridgeMode) session.write("\u0003")
                session.terminalSession.finishIfRunning()
                session.close()
            } catch (_: Exception) {
            }
        }

        _serverSession.value = null
        chrootBridgeMode = false
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    @Synchronized
    fun resetAutoStartFlag() {
        hasInitialAutoStarted = false
    }

    @Synchronized
    fun autoStartOnAppLaunch(context: Context) {
        if (AuthPreferences.currentRemoteMode) {
            // The server is another machine managed over SSH: no local bootstrap needed
            if (hasInitialAutoStarted) return
            if (!ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) return
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteAutoStart(context)
            return
        }
        if (hasInitialAutoStarted) {
            Log.d(
                TAG,
                "[ServerManager] Initial auto-start already executed for this process, skipping autoStartOnAppLaunch"
            )
            return
        }
        if (!LocalEnvironmentManager.isInstalled(context)) {
            Log.d(TAG, "[ServerManager] Bootstrap not installed yet, deferring auto-start until installation completes")
            return
        }
        if (!hasServerScript(context)) {
            Log.d(TAG, "[ServerManager] No server executable found in home directory, skipping autoStartOnAppLaunch")
            return
        }
        if (!ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) {
            // the server starts with the agent flags: wait for the first-launch agent choice
            Log.d(TAG, "[ServerManager] Agents not chosen yet, deferring auto-start until the choice is made")
            return
        }
        hasInitialAutoStarted = true
        startServer(context, forceRestart = false)
    }

    fun startServer(context: Context, forceRestart: Boolean = false) {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteStart(context, forceRestart)
            return
        }
        if (hasServerScript(context)) {
            hasInitialAutoStarted = true
        }
        activeJob?.cancel()
        activeJob = managerScope.launch {
            startServerInternal(context, forceRestart)
        }
    }

    private suspend fun startServerInternal(context: Context, forceRestart: Boolean) {
        val current = _status.value
        var existingSession = _serverSession.value

        val appContext = context.applicationContext
        if (!LocalEnvironmentManager.isInstalled(appContext)) {
            Log.d(TAG, "[ServerManager] Bootstrap not installed, skipping server start")
            return
        }

        if (ChrootManager.isActive(appContext)) {
            if (!forceRestart && existingSession != null && !existingSession.isExited.value && (current is LocalServerStatus.Running || current is LocalServerStatus.Starting)) {
                Log.d(TAG, "[ServerManager] Server session already running, skipping start")
                return
            }
            if (forceRestart && existingSession != null) {
                retireServerSession(existingSession)
                existingSession = null
            }
            startChrootServer(appContext, forceRestart, existingSession)
            return
        }

        val bridgeUpdated = ensureBridgeBinary(appContext)
        if (!forceRestart && !bridgeUpdated && existingSession != null && !existingSession.isExited.value && (current is LocalServerStatus.Running || current is LocalServerStatus.Starting)) {
            Log.d(TAG, "[ServerManager] Server session already running with current bridge binary, skipping start")
            return
        }

        // a restart or bridge binary update always stops the old bridge gracefully and launches a fresh session
        if ((forceRestart || bridgeUpdated) && existingSession != null) {
            if (bridgeUpdated) {
                Log.i(TAG, "[ServerManager] Authoritative bridge updated; stopping old bridge cleanly before restart")
                requestBridgeShutdown()
            }
            retireServerSession(existingSession)
            existingSession = null
        } else if (bridgeUpdated) {
            val healthUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/health"
            if (bridgeStillUp(healthUrl)) {
                Log.i(TAG, "[ServerManager] Stopping orphaned old bridge on $healthUrl before launching updated binary")
                requestBridgeShutdown()
                withTimeoutOrNull(5_000L) { while (bridgeStillUp(healthUrl)) delay(250) }
            }
        }
        // the bridge starts Claude Code through the app's launcher (--claude-bin)
        LocalEnvironmentManager.ensureGlibcEnvironment(appContext)
        LocalEnvironmentManager.ensureClaudeWrapper(appContext)
        // after an app update the package hooks and the dpkg wrapper are refreshed here too, not only in a new terminal
        TermuxRelocation.ensurePackageHooks(appContext)
        // termux-* commands: AntiGem's dispatcher, and the termux-api package that provides the commands
        LocalEnvironmentManager.ensureTermuxApiDispatcher(appContext)
        LocalEnvironmentManager.ensureTermuxApiPackage(appContext)

        val command = resolveServerCommand(appContext)
        if (command == null) {
            Log.d(TAG, "[ServerManager] No start or server executable found in home directory")
            return
        }

        _status.value = LocalServerStatus.Starting

        // If a persistent terminal session is already alive, reuse it and execute command inside it
        if (existingSession != null && !existingSession.isExited.value) {
            Log.d(TAG, "[ServerManager] Reusing active persistent terminal session to launch: $command")
            existingSession.write("\u0003")
            delay(150)
            existingSession.write("cd \$HOME && $command\n")
            _status.value = LocalServerStatus.Running()
            return
        }

        Log.d(
            TAG,
            "[ServerManager] Spawning dedicated persistent terminal session for server runner with initialCommand: $command"
        )

        val session = withContext(Dispatchers.Main) {
            LocalPtySession(
                id = "server-runner-pty",
                initialTitle = "服务器运行器",
                context = appContext,
                isSsh = false,
                initialCommand = command,
                initialCols = 80,
                initialRows = 24
            )
        }

        _serverSession.value = session
        _status.value = LocalServerStatus.Running()

        exitObserverJob?.cancel()
        exitObserverJob = managerScope.launch {
            session.isExited.collect { isExited ->
                if (isExited) {
                    _status.value = LocalServerStatus.Stopped(exitCode = 0)
                }
            }
        }
    }

    /** In the Ubuntu chroot the bridge runs detached; the server session only follows its log. */
    @Volatile
    private var chrootBridgeMode = false
    private var chrootContext: Context? = null

    /**
     * The Ubuntu chroot: mounts it, puts this app's Linux bridge into it and starts the bridge there detached, so the
     * exit setting can keep it working while AntiGem is closed. A bridge still running from before (closed with
     * "Keep running") is kept when it is this app's bridge, so agents at work are not interrupted.
     * The Server Runner terminal follows the bridge's log.
     */
    private suspend fun startChrootServer(context: Context, forceRestart: Boolean, existingSession: LocalPtySession?) {
        _status.value = LocalServerStatus.Starting
        chrootContext = context
        val start = ChrootManager.start(context, withBridge = true)
        if (!start.ok) {
            Log.e(TAG, "[ServerManager] Ubuntu chroot start failed: ${start.message}")
            _status.value = LocalServerStatus.Error("Ubuntu chroot：${start.message}")
            return
        }
        // the chroot's own ports (an install from before they existed still had the Termux defaults; set ones stay)
        AuthPreferences.getInstance(context).applyLocalRuntimeUrls(chroot = true)
        val healthUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/health"
        val command = resolveServerCommand(context)
        if (command == null) {
            _status.value = LocalServerStatus.Error("没有桥接服务命令")
            return
        }
        // the running bridge is kept only when it is this app's binary started with the same command (token, ports,
        // agents): a changed setting must reach the bridge
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val reuse = !forceRestart && !start.bridgeUpdated && start.bridgePid != null &&
            prefs.getString(KEY_CHROOT_BRIDGE_COMMAND, null) == command && bridgeHealthy(healthUrl)
        if (!reuse) {
            if (start.bridgePid != null) {
                // let it stop its agents cleanly; bridge-start ends whatever is left
                requestBridgeShutdown()
                withTimeoutOrNull(5_000L) { while (bridgeStillUp(healthUrl)) delay(250) }
            }
            val r = ChrootManager.startBridge(context, command)
            if (!r.ok) {
                Log.e(TAG, "[ServerManager] Ubuntu chroot bridge start failed: ${r.message()}")
                _status.value = LocalServerStatus.Error("Ubuntu chroot 桥接服务：${r.message()}")
                return
            }
            prefs.edit().putString(KEY_CHROOT_BRIDGE_COMMAND, command).apply()
        } else {
            Log.d(TAG, "[ServerManager] Reusing the bridge already running in the Ubuntu chroot (pid ${start.bridgePid})")
        }
        chrootBridgeMode = true
        existingSession?.let { runCatching { it.close() } }
        val session = withContext(Dispatchers.Main) {
            LocalPtySession(
                id = "server-runner-pty",
                initialTitle = "服务器运行器",
                context = context,
                isSsh = false,
                initialCols = 80,
                initialRows = 24,
                rawShellArgs = ChrootManager.bridgeLogArgs(context)
            )
        }
        _serverSession.value = session
        _status.value = LocalServerStatus.Running()
        // the status follows the bridge (closing the log view does not stop it)
        exitObserverJob?.cancel()
        exitObserverJob = managerScope.launch {
            delay(15_000L)
            var misses = 0
            while (isActive && chrootBridgeMode) {
                misses = if (bridgeStillUp(healthUrl)) 0 else misses + 1
                if (misses >= 3) {
                    _status.value = LocalServerStatus.Stopped(exitCode = null)
                    break
                }
                delay(10_000L)
            }
        }
    }

    /**
     * The Ubuntu chroot was stopped on its page (its bridge went with it): the server shows stopped at once, without
     * the shutdown request and waits of a normal stop.
     */
    fun onChrootStopped() {
        if (!chrootBridgeMode) return
        exitObserverJob?.cancel()
        exitObserverJob = null
        RuntimeBridgeHooks.notifyLocalStopped()
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    private suspend fun stopChrootServer() {
        exitObserverJob?.cancel()
        exitObserverJob = null
        val healthUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/health"
        requestBridgeShutdown()
        withTimeoutOrNull(5_000L) { while (bridgeStillUp(healthUrl)) delay(250) }
        chrootContext?.let { ChrootManager.stopBridge(it) }
        RuntimeBridgeHooks.notifyLocalStopped()
        // the log session stays, so its last lines remain readable
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    private suspend fun requestBridgeShutdown() = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/shutdown")
                .post("{}".toRequestBody(null))
                .build()
            RuntimeBridgeHooks.fastHttpClient().newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }

    private fun bridgeHealthy(healthUrl: String): Boolean = try {
        RuntimeBridgeHooks.fastHttpClient().newCall(Request.Builder().url(healthUrl).get().build()).execute().use { it.isSuccessful }
    } catch (_: Exception) {
        false
    }

    /**
     * A restart starts the bridge in a new terminal session instead of typing the command into the old one. The old
     * session can still be running the bridge while it stops (it drops the app's connection first, then stops the
     * agents and the hub), and the Ctrl+C sent to stop it also ends zsh's `-c` line, so its `exec login` never ran:
     * the session closed and the typed start command was lost (the server stopped and did not come back).
     * Waits until the old bridge is gone (its session ended or its port refuses connections, 15 s at most), then
     * closes that session.
     */
    private suspend fun retireServerSession(session: LocalPtySession) {
        _status.value = LocalServerStatus.Starting
        // its exit must not mark the new server stopped
        exitObserverJob?.cancel()
        exitObserverJob = null
        val healthUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/health"
        withTimeoutOrNull(15_000L) {
            while (!session.isExited.value && bridgeStillUp(healthUrl)) delay(250)
        }
        if (!session.isExited.value) session.close()
    }

    /** False once the bridge's port refuses connections; a slow answer while it stops still counts as up. */
    private fun bridgeStillUp(healthUrl: String): Boolean = try {
        RuntimeBridgeHooks.fastHttpClient().newCall(Request.Builder().url(healthUrl).get().build()).execute().close()
        true
    } catch (_: java.net.ConnectException) {
        false
    } catch (_: Exception) {
        true
    }

    fun stopServer() {
        if (AuthPreferences.currentRemoteMode) {
            RuntimeBridgeHooks.remoteStop()
            return
        }
        activeJob?.cancel()
        activeJob = managerScope.launch {
            stopServerInternal()
        }
    }

    private suspend fun stopServerInternal() {
        _status.value = LocalServerStatus.Stopping
        if (chrootBridgeMode) {
            stopChrootServer()
            return
        }

        val bridgeUrl = AuthPreferences.currentBridgeHttpUrl
        val session = _serverSession.value

        // 1. Send graceful shutdown HTTP request to the Go IDE bridge
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url("$bridgeUrl/api/shutdown")
                    .post("{}".toRequestBody(null))
                    .build()
                RuntimeBridgeHooks.fastHttpClient().newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }

        // 2. Also send Ctrl+C to persistent PTY terminal session
        if (session != null && !session.isExited.value) {
            try {
                session.write("\u0003")
            } catch (_: Exception) {
            }
        }

        // 3. Send pkill to terminate any child tree processes (agy daemon, child node processes)
        if (session != null && !session.isExited.value) {
            try {
                session.write("pkill -f gemini-server; pkill -f 'server -f'; pkill -f 'agy '\n")
            } catch (_: Exception) {
            }
        }

        // 4. Wait for SystemConnectionState to transition to Offline
        withTimeoutOrNull(2500L) {
            while (!RuntimeBridgeHooks.isBridgeOffline()) {
                delay(150)
            }
        }

        RuntimeBridgeHooks.notifyLocalStopped()
        // Retain _serverSession.value so terminal logs and history remain fully visible in the dialog
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    /** Restarts the server and waits until it is starting again (agent selection changed). */
    suspend fun restartServerAndWait(context: Context) {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteRestartAndWait(context)
            return
        }
        hasInitialAutoStarted = true
        activeJob?.cancel()
        _status.value = LocalServerStatus.Starting
        stopServerInternal()
        delay(200)
        startServerInternal(context, forceRestart = true)
    }

    /**
     * Stops the server and ends its terminal session for good (the app restarts next, e.g. after the agent
     * selection changed): nothing of the old server may keep running.
     */
    suspend fun stopServerCompletely() {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteStopCompletely()
            return
        }
        hasInitialAutoStarted = true
        activeJob?.cancel()
        stopServerInternal()
        // let the bridge finish stopping its children (Claude processes, the AGY hub) before the session is closed
        withTimeoutOrNull(5_000L) {
            while (!RuntimeBridgeHooks.isBridgeOffline()) {
                delay(150)
            }
        }
        forceKillAll()
    }

    fun restartServer(context: Context) {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteRestart(context)
            return
        }
        hasInitialAutoStarted = true
        activeJob?.cancel()
        activeJob = managerScope.launch {
            _status.value = LocalServerStatus.Starting
            stopServerInternal()
            delay(200)
            startServerInternal(context, forceRestart = true)
        }
    }
}
