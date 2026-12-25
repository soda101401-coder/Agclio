package ai.antigem.data.local

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

enum class RootAccessState {
    GRANTED_FULL,
    GRANTED_RESTRICTED,
    NOT_GRANTED_OR_HIDDEN,
    UNAVAILABLE,
}

data class RootDiagnosticReport(
    val state: RootAccessState,
    val suBinary: String?,
    val uid: Int?,
    val idOutput: String?,
    val selinuxContext: String?,
    val selinuxMode: String?,
    val managerHint: String?,
    val globalMountNs: Boolean?,
    val chrootProbePassed: Boolean,
    val chrootProbeOutput: String?,
    val dataMountFlags: String?,
    val phantomProcessLimit: String?,
    val recentAvcDenials: List<String> = emptyList(),
    val timedOut: Boolean = false,
    val errorDetail: String? = null,
) {
    val isGrantedFull: Boolean get() = state == RootAccessState.GRANTED_FULL

    fun toCopyableReport(): String = buildString {
        appendLine("Agclio Root Diagnostic Report")
        appendLine("state=$state")
        val deviceName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "unknown" }
        appendLine("device=$deviceName (API ${Build.VERSION.SDK_INT})")
        appendLine("su=${suBinary ?: "none"}")
        appendLine("uid=${uid?.toString() ?: "unknown"}")
        if (!idOutput.isNullOrBlank()) appendLine("id=$idOutput")
        if (!managerHint.isNullOrBlank()) appendLine("manager=$managerHint")
        if (!selinuxMode.isNullOrBlank() || !selinuxContext.isNullOrBlank()) {
            appendLine("selinux=${selinuxMode ?: "unknown"} (${selinuxContext ?: "unknown"})")
        }
        appendLine("global_mount_ns=${globalMountNs?.toString() ?: "unknown"}")
        appendLine("chroot_probe=${if (chrootProbePassed) "ok" else "failed"} ${chrootProbeOutput.orEmpty()}".trim())
        if (!dataMountFlags.isNullOrBlank()) appendLine("data_mount=$dataMountFlags")
        if (!phantomProcessLimit.isNullOrBlank()) appendLine("phantom_limit=$phantomProcessLimit")
        if (timedOut) appendLine("timed_out=true")
        if (!errorDetail.isNullOrBlank()) appendLine("error=$errorDetail")
        if (recentAvcDenials.isNotEmpty()) {
            appendLine("avc_denials:")
            recentAvcDenials.forEach { appendLine("  $it") }
        }
    }.trimEnd()
}

/**
 * Unified Root discovery, self-check diagnostics, and host helper utilities.
 * Supports Magisk (v27-v31+), KernelSU / KernelSU Next, APatch, and rooted Android VMs.
 */
object RootAccessManager {
    private const val PROBE_TIMEOUT_SECONDS = 15L
    private const val MAX_CAPTURE_BYTES = 32 * 1024

    private val KNOWN_SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/vendor/bin/su",
        "/su/bin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
    )

    /**
     * Ordered candidates for invoking `su`.
     * Visible executable paths come first; bare `"su"` is always included so
     * KernelSU / APatch / Magisk v31+ (which may hide absolute paths from app-UID stat)
     * can still resolve through PATH once the user grants access.
     */
    fun suCandidates(): List<String> = buildList {
        KNOWN_SU_PATHS.forEach { path ->
            if (File(path).let { it.isFile && it.canExecute() }) add(path)
        }
        add("su")
        add("/system/bin/su")
    }.distinct()

    fun resolveSuBinary(): String =
        KNOWN_SU_PATHS.firstOrNull { File(it).let { f -> f.isFile && f.canExecute() } } ?: "su"

    fun probeRoot(context: Context): RootDiagnosticReport {
        val chrootPackaged = LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.ROOT)
        if (!chrootPackaged) {
            return RootDiagnosticReport(
                state = RootAccessState.UNAVAILABLE,
                suBinary = null,
                uid = null,
                idOutput = null,
                selinuxContext = null,
                selinuxMode = null,
                managerHint = null,
                globalMountNs = null,
                chrootProbePassed = false,
                chrootProbeOutput = null,
                dataMountFlags = null,
                phantomProcessLimit = null,
                errorDetail = "Root Chroot backend is not packaged in this build.",
            )
        }
        val chrootBinary = LinuxEnvironmentManager.executorFiles(context, LinuxExecutor.ROOT)
            .firstOrNull()
            ?.absolutePath
        val script = buildProbeScript(chrootBinary)
        var lastReport: RootDiagnosticReport? = null
        for (candidate in suCandidates()) {
            val execResult = runSuScript(candidate, script, PROBE_TIMEOUT_SECONDS)
            if (execResult.spawnFailed) {
                lastReport = RootDiagnosticReport(
                    state = RootAccessState.NOT_GRANTED_OR_HIDDEN,
                    suBinary = candidate,
                    uid = null,
                    idOutput = null,
                    selinuxContext = null,
                    selinuxMode = null,
                    managerHint = null,
                    globalMountNs = null,
                    chrootProbePassed = false,
                    chrootProbeOutput = null,
                    dataMountFlags = null,
                    phantomProcessLimit = null,
                    errorDetail = execResult.errorDetail,
                )
                continue
            }
            val parsed = parseProbeOutput(
                suBinary = candidate,
                exitCode = execResult.exitCode,
                timedOut = execResult.timedOut,
                output = execResult.output,
                chrootBinaryPath = chrootBinary,
            )
            if (parsed.state == RootAccessState.GRANTED_FULL ||
                parsed.state == RootAccessState.GRANTED_RESTRICTED ||
                parsed.timedOut
            ) {
                return parsed
            }
            lastReport = parsed
        }
        return lastReport ?: RootDiagnosticReport(
            state = RootAccessState.NOT_GRANTED_OR_HIDDEN,
            suBinary = null,
            uid = null,
            idOutput = null,
            selinuxContext = null,
            selinuxMode = null,
            managerHint = null,
            globalMountNs = null,
            chrootProbePassed = false,
            chrootProbeOutput = null,
            dataMountFlags = null,
            phantomProcessLimit = null,
            errorDetail = "No accessible su binary found.",
        )
    }

    /**
     * Disables Android 12+ Phantom Process Killer restrictions using verified root privileges.
     */
    fun disablePhantomProcessKiller(): Result<String> {
        val cmd = listOf(
            "device_config set_sync_disabled_for_tests persistent",
            "device_config put activity_manager max_phantom_processes 2147483647",
            "settings put global settings_enable_monitor_phantom_procs false",
        ).joinToString(" && ")
        return runRootCommand(cmd, timeoutSeconds = 15L)
    }

    fun runRootCommand(command: String, timeoutSeconds: Long = PROBE_TIMEOUT_SECONDS): Result<String> {
        var lastError = "Root command failed"
        for (candidate in suCandidates()) {
            val result = runSuScript(candidate, command, timeoutSeconds)
            if (result.spawnFailed) {
                lastError = result.errorDetail ?: lastError
                continue
            }
            if (!result.timedOut && result.exitCode == 0) {
                return Result.success(result.output.trim())
            }
            lastError = when {
                result.timedOut -> "Root command timed out after ${timeoutSeconds}s"
                result.output.isNotBlank() -> result.output.trim()
                else -> "Root command exited with code ${result.exitCode}"
            }
        }
        return Result.failure(IllegalStateException(lastError))
    }

    internal fun buildProbeScript(chrootBinaryPath: String?): String {
        val quotedChroot = chrootBinaryPath?.let { "'" + it.replace("'", "'\"'\"'") + "'" }
        return buildString {
            appendLine("echo 'AGCLIO_ROOT_PROBE_START'")
            appendLine("printf 'UID=%s\\n' \"$(id -u 2>/dev/null)\"")
            appendLine("printf 'ID=%s\\n' \"$(id 2>/dev/null)\"")
            appendLine("printf 'SELINUX_CTX=%s\\n' \"$(cat /proc/self/attr/current 2>/dev/null | tr -d '\\0')\"")
            appendLine("printf 'SELINUX_MODE=%s\\n' \"$(getenforce 2>/dev/null)\"")
            appendLine("MGR=''")
            appendLine("if command -v magisk >/dev/null 2>&1; then MGR=\"Magisk $(magisk -V 2>/dev/null)\";")
            appendLine("elif [ -x /data/adb/ksu/bin/ksud ]; then MGR=\"KernelSU $(/data/adb/ksu/bin/ksud --version 2>/dev/null)\";")
            appendLine("elif [ -d /data/adb/ap ]; then MGR='APatch';")
            appendLine("elif [ -d /data/adb/magisk ]; then MGR='Magisk';")
            appendLine("fi")
            appendLine("printf 'MANAGER=%s\\n' \"\$MGR\"")
            appendLine("SELF_NS=$(readlink /proc/self/ns/mnt 2>/dev/null)")
            appendLine("INIT_NS=$(readlink /proc/1/ns/mnt 2>/dev/null)")
            appendLine("if [ -n \"\$SELF_NS\" ] && [ \"\$SELF_NS\" = \"\$INIT_NS\" ]; then echo 'GLOBAL_NS=1'; else echo 'GLOBAL_NS=0'; fi")
            appendLine("DATA_MNT=$(awk '\$2==\"/data\"{print \$4; exit}' /proc/mounts 2>/dev/null)")
            appendLine("printf 'DATA_MOUNT=%s\\n' \"\$DATA_MNT\"")
            appendLine("PPK=$(dumpsys activity settings 2>/dev/null | grep -m1 max_phantom_processes | tr -d '\\r')")
            appendLine("printf 'PHANTOM=%s\\n' \"\$PPK\"")
            if (quotedChroot != null) {
                appendLine("CHROOT_OUT=$($quotedChroot --probe 2>&1)")
                appendLine("CHROOT_RC=$?")
                appendLine("printf 'CHROOT_RC=%s\\n' \"\$CHROOT_RC\"")
                appendLine("printf 'CHROOT_OUT=%s\\n' \"$(printf '%s' \"\$CHROOT_OUT\" | tr '\\n' ' ')\"")
                appendLine("if [ \"\$CHROOT_RC\" != '0' ]; then")
                appendLine("  dmesg 2>/dev/null | grep 'avc: denied' | tail -n 5 | while IFS= read -r line; do printf 'AVC=%s\\n' \"\$line\"; done")
                appendLine("fi")
            } else {
                appendLine("echo 'CHROOT_RC=127'")
                appendLine("echo 'CHROOT_OUT=missing'")
            }
            appendLine("echo 'AGCLIO_ROOT_PROBE_END'")
        }
    }

    internal fun parseProbeOutput(
        suBinary: String,
        exitCode: Int,
        timedOut: Boolean,
        output: String,
        chrootBinaryPath: String?,
    ): RootDiagnosticReport {
        if (timedOut) {
            return RootDiagnosticReport(
                state = RootAccessState.NOT_GRANTED_OR_HIDDEN,
                suBinary = suBinary,
                uid = null,
                idOutput = null,
                selinuxContext = null,
                selinuxMode = null,
                managerHint = null,
                globalMountNs = null,
                chrootProbePassed = false,
                chrootProbeOutput = null,
                dataMountFlags = null,
                phantomProcessLimit = null,
                timedOut = true,
                errorDetail = "su timed out waiting for authorization or response.",
            )
        }
        val lines = output.lineSequence().map { it.trimEnd('\r') }.toList()
        if (!lines.any { it == "AGCLIO_ROOT_PROBE_START" }) {
            return RootDiagnosticReport(
                state = RootAccessState.NOT_GRANTED_OR_HIDDEN,
                suBinary = suBinary,
                uid = null,
                idOutput = null,
                selinuxContext = null,
                selinuxMode = null,
                managerHint = null,
                globalMountNs = null,
                chrootProbePassed = false,
                chrootProbeOutput = null,
                dataMountFlags = null,
                phantomProcessLimit = null,
                errorDetail = output.trim().ifBlank { "su exited with code $exitCode" },
            )
        }
        val fields = mutableMapOf<String, String>()
        val avcDenials = mutableListOf<String>()
        for (line in lines) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq)
            val value = line.substring(eq + 1).trim()
            if (key == "AVC") {
                if (value.isNotBlank()) avcDenials += value
            } else if (value.isNotBlank()) {
                fields[key] = value
            }
        }
        val uid = fields["UID"]?.toIntOrNull()
        val chrootRc = fields["CHROOT_RC"]?.toIntOrNull()
        val chrootPassed = chrootBinaryPath != null && chrootRc == 0
        val state = when {
            uid == 0 && chrootPassed -> RootAccessState.GRANTED_FULL
            uid != null -> RootAccessState.GRANTED_RESTRICTED
            else -> RootAccessState.NOT_GRANTED_OR_HIDDEN
        }
        val detail = when {
            state == RootAccessState.GRANTED_FULL -> null
            uid != null && uid != 0 -> "Root manager granted restricted UID ($uid instead of 0)."
            !chrootPassed -> fields["CHROOT_OUT"] ?: "Root Chroot probe failed (exit=${chrootRc ?: -1})."
            else -> output.trim().ifBlank { "Root verification failed." }
        }
        return RootDiagnosticReport(
            state = state,
            suBinary = suBinary,
            uid = uid,
            idOutput = fields["ID"],
            selinuxContext = fields["SELINUX_CTX"],
            selinuxMode = fields["SELINUX_MODE"],
            managerHint = fields["MANAGER"],
            globalMountNs = fields["GLOBAL_NS"]?.let { it == "1" },
            chrootProbePassed = chrootPassed,
            chrootProbeOutput = fields["CHROOT_OUT"],
            dataMountFlags = fields["DATA_MOUNT"],
            phantomProcessLimit = fields["PHANTOM"],
            recentAvcDenials = avcDenials,
            timedOut = false,
            errorDetail = detail,
        )
    }

    private data class SuExecResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean,
        val spawnFailed: Boolean = false,
        val errorDetail: String? = null,
    )

    private fun runSuScript(suBinary: String, script: String, timeoutSeconds: Long): SuExecResult {
        val process = try {
            ProcessBuilder(suBinary, "-c", script)
                .redirectErrorStream(true)
                .start()
        } catch (e: IOException) {
            return SuExecResult(
                exitCode = 127,
                output = "",
                timedOut = false,
                spawnFailed = true,
                errorDetail = e.message ?: "Unable to execute $suBinary",
            )
        }
        val captured = java.io.ByteArrayOutputStream()
        val reader = Thread {
            try {
                val buf = ByteArray(4096)
                while (true) {
                    val count = process.inputStream.read(buf)
                    if (count < 0) break
                    synchronized(captured) {
                        val remaining = MAX_CAPTURE_BYTES - captured.size()
                        if (remaining > 0) captured.write(buf, 0, minOf(remaining, count))
                    }
                }
            } catch (_: IOException) {
            }
        }.apply { isDaemon = true; start() }
        return try {
            process.outputStream.close()
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(300)
                val out = synchronized(captured) { captured.toByteArray().decodeToString() }
                SuExecResult(exitCode = -1, output = out, timedOut = true)
            } else {
                reader.join(500)
                val out = synchronized(captured) { captured.toByteArray().decodeToString() }
                SuExecResult(exitCode = process.exitValue(), output = out, timedOut = false)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            SuExecResult(exitCode = -1, output = "", timedOut = true)
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
