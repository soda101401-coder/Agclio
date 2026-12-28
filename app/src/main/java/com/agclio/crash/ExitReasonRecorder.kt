package com.agclio.crash

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Collects historical abnormal process exits (`REASON_CRASH_NATIVE`, `REASON_ANR`,
 * `REASON_LOW_MEMORY`, `REASON_INITIALIZATION_FAILURE`, `REASON_SIGNALED`) via
 * `ActivityManager.getHistoricalProcessExitReasons` (API 30+), persists raw native
 * tombstones, and writes a readable diagnostic report for native/Rust crashes.
 */
object ExitReasonRecorder {
    private const val TAG = "ExitReasonRecorder"
    private const val PREFS_NAME = "agclio_crash_exit_state"
    private const val KEY_LAST_EXIT_TS = "last_exit_timestamp"
    private const val KEY_LAST_JAVA_CRASH_TS = "last_java_crash_timestamp"
    private const val MAX_EXIT_RECORDS = 20
    private const val MAX_TRACE_FILES = 20
    private const val MAX_REPORT_CHARS = 200_000
    private const val JAVA_CRASH_DEDUP_WINDOW_MS = 30_000L

    private val ABNORMAL_REASONS = setOf(
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_SIGNALED,
    )

    fun nativeReportFile(context: Context): File = File(context.filesDir, "crash/last_native_crash.txt")

    fun tracesDir(context: Context): File = File(context.filesDir, "crash/traces")

    internal fun markJavaCrash(context: Context, timestampMs: Long = System.currentTimeMillis()) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_JAVA_CRASH_TS, timestampMs)
                .commit()
        }
    }

    fun collect(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val records = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_RECORDS)
        }.getOrNull().orEmpty()
        if (records.isEmpty()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastSeen = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        val newestTs = records.maxOf { it.timestamp }

        // First run: establish baseline without dumping unrelated pre-existing history.
        if (lastSeen == 0L) {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, newestTs).apply()
            return
        }

        val lastJavaCrashTs = prefs.getLong(KEY_LAST_JAVA_CRASH_TS, 0L)
        val fresh = records
            .filter { it.timestamp > lastSeen && it.reason in ABNORMAL_REASONS }
            .sortedBy { it.timestamp }

        if (newestTs > lastSeen) {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, newestTs).apply()
        }
        if (fresh.isEmpty()) return

        var latestNativeReport: String? = null
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)

        for (info in fresh) {
            if (lastJavaCrashTs > 0L && kotlin.math.abs(info.timestamp - lastJavaCrashTs) <= JAVA_CRASH_DEDUP_WINDOW_MS) {
                continue
            }
            val header = buildString {
                appendLine("Agclio abnormal exit report")
                appendLine("Time: ${fmt.format(Date(info.timestamp))}")
                appendLine("Process: ${info.processName} (pid=${info.pid})")
                appendLine("Reason: ${reasonName(info.reason)} (status=${info.status})")
                appendLine("Importance: ${info.importance}, PSS=${info.pss}KB, RSS=${info.rss}KB")
                if (!info.description.isNullOrBlank()) {
                    appendLine("Description: ${info.description}")
                }
            }
            val traceText = if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                describeNativeTrace(context, info)
            } else {
                readPlainTrace(info)
            }
            val fullReport = buildString {
                append(header)
                appendLine()
                append(traceText)
            }.let {
                if (it.length > MAX_REPORT_CHARS) it.take(MAX_REPORT_CHARS) + "\n… (cut)" else it
            }
            Log.w(TAG, "Recorded abnormal exit: reason=${reasonName(info.reason)} pid=${info.pid}")
            if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || latestNativeReport == null) {
                latestNativeReport = fullReport
            }
        }

        latestNativeReport?.let { report ->
            runCatching {
                nativeReportFile(context).apply { parentFile?.mkdirs() }.writeText(report)
            }.onFailure { Log.w(TAG, "Failed writing native crash report", it) }
        }
    }

    private fun describeNativeTrace(context: Context, info: ApplicationExitInfo): String {
        val bytes = runCatching {
            info.traceInputStream?.use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return "trace: (empty)"

        runCatching {
            val dir = tracesDir(context).apply { mkdirs() }
            File(dir, "tombstone-${info.timestamp}-${info.pid}.pb").writeBytes(bytes)
            pruneTraceFiles(dir)
        }.onFailure { Log.w(TAG, "Failed saving raw tombstone", it) }

        return TombstoneParser.parse(bytes)
            ?: TombstoneParser.extractPrintableHead(bytes)
            ?: "trace: (binary tombstone unreadable, ${bytes.size} bytes)"
    }

    private fun readPlainTrace(info: ApplicationExitInfo): String {
        val bytes = runCatching {
            info.traceInputStream?.use { stream ->
                val buf = ByteArray(16 * 1024)
                val read = stream.read(buf)
                if (read > 0) buf.copyOf(read) else ByteArray(0)
            }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return "trace: (none)"
        return TombstoneParser.extractPrintableHead(bytes) ?: "trace: (${bytes.size} bytes)"
    }

    private fun pruneTraceFiles(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".pb") } ?: return
        if (files.size <= MAX_TRACE_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_TRACE_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        else -> "REASON($reason)"
    }
}
