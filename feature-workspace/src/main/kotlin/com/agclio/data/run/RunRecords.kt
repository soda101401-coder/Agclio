package com.agclio.data.run

import android.content.Context
import com.agclio.data.local.AtomicFiles
import com.agclio.data.local.RunProcessHost
import com.agclio.data.local.RuntimeHostKind
import com.agclio.data.local.RuntimeHostPhase
import com.agclio.data.local.RuntimeHostSession
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RustPublicServices
import com.agclio.domain.util.sha256Hex
import com.agclio.data.preferences.AuthPreferences
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

/** APP run-tab metadata, not another process registry. No log, PID or separate authentication credentials.
 * Native host tickets are the only authority for a recovered live process. */
internal class RunRecords(private val file: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "run-tabs-v1.json"))

    fun read(): List<RunEntry> {
        if (!file.exists()) return emptyList()
        val records = JSONArray(file.readText())
        return (0 until records.length()).map { decode(records.getJSONObject(it)) }
    }

    fun write(rows: List<RunEntry>) {
        val array = JSONArray()
        rows.forEach { array.put(encode(it)) }
        AtomicFiles.writeBytesAtomic(file, array.toString().toByteArray(Charsets.UTF_8), ownerOnly = true, fsyncDir = true)
    }

    private fun encode(row: RunEntry) = JSONObject().apply {
        put("id", row.id); put("attempt", row.attemptId); put("owner", row.owner)
        put("name", row.name); put("command", row.command); put("folder", row.folder)
        put("origin", row.origin); put("status", row.status.name); put("resultSeen", row.resultSeen)
        put("startedAt", row.startedAt); put("finishedAt", row.finishedAt ?: JSONObject.NULL)
        put("exitCode", row.exitCode ?: JSONObject.NULL)
        put("executionId", row.executionId ?: JSONObject.NULL)
        put("editorWorkspaceKey", row.editorWorkspaceKey ?: JSONObject.NULL)
        row.hostTicket?.let { ticket ->
            put("host", JSONObject().put("generation", ticket.generation).put("request", ticket.requestId)
                .put("runtime", ticket.runtimeId).put("environment", ticket.environment).put("kind", ticket.kind.name)
                .put("profile", ticket.profile))
        }
        row.previewBinding?.let { put("preview", it.savedReceipt()) }
    }

    private fun decode(value: JSONObject): RunEntry {
        val status = RunStatus.valueOf(value.getString("status"))
        return RunEntry(
            id = value.getString("id"), attemptId = value.getString("attempt"), owner = value.getString("owner"),
            name = value.getString("name"), command = value.getString("command"), folder = value.getString("folder"),
            session = null, status = if (status == RunStatus.RUNNING) RunStatus.UNKNOWN else status,
            startedAt = value.getLong("startedAt"), finishedAt = value.optLong("finishedAt").takeIf { it > 0 },
            exitCode = if (value.isNull("exitCode")) null else value.getInt("exitCode"),
            origin = value.getString("origin"), executionId = value.optString("executionId").takeUnless { value.isNull("executionId") },
            editorWorkspaceKey = value.optString("editorWorkspaceKey").takeUnless { value.isNull("editorWorkspaceKey") },
            resultSeen = value.optBoolean("resultSeen"),
            hostTicket = value.optJSONObject("host")?.let { RunProcessHost.Ticket(it.getString("generation"),
                it.getString("request"), it.getString("runtime"), it.getString("environment"),
                RuntimeHostKind.valueOf(it.getString("kind")), it.optString("profile")) },
            previewBinding = value.optJSONObject("preview")?.let(com.agclio.data.webpreview.WebPreviewBinding::restoreReceipt)
        )
    }
}

internal fun runOwner(context: Context): String? {
    val profile = AgentPersistentStorage.activeProfileOrNull(context) ?: return null
    val ssh = if (AuthPreferences.remoteShell) AuthPreferences.getInstance(context).getSshSettingsSync() else null
    return sha256Hex(RustPublicServices.projectRegistryOwner() + "\n" + profile + "\n" +
        (ssh?.let { "${it.user}@${it.host}:${it.port}\n${it.password}" } ?: "local"))
}

internal fun RunEntry.projectReceipt(receipt: RuntimeHostSession?, generation: String?): RunEntry {
    val ticket = hostTicket ?: return this
    if (receipt == null || !RunProcessHost.run { ticket.matches(receipt) } ||
        executionId != null && receipt.executionId != null && executionId != receipt.executionId) {
        return if (status == RunStatus.RUNNING) copy(status = RunStatus.UNKNOWN) else this
    }
    val phase = receipt.phase
    val state = when (phase) {
        RuntimeHostPhase.RUNNING -> if (generation == ticket.generation) RunStatus.RUNNING else RunStatus.UNKNOWN
        RuntimeHostPhase.EXITED -> if (receipt.exitCode == 0) RunStatus.SUCCEEDED else RunStatus.UNKNOWN
        RuntimeHostPhase.NONZERO -> if (receipt.exitCode != null && receipt.exitCode != 0) RunStatus.FAILED else RunStatus.UNKNOWN
        RuntimeHostPhase.FAILED -> RunStatus.FAILED
        RuntimeHostPhase.CANCELLED -> RunStatus.STOPPED
        else -> RunStatus.UNKNOWN
    }
    return copy(status = state, resultSeen = resultSeen && status == state, executionId = receipt.executionId ?: executionId,
        exitCode = if (state in setOf(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.STOPPED)) receipt.exitCode else null,
        startedAt = receipt.startedAt, finishedAt = receipt.finishedAt.takeIf { state in setOf(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.STOPPED) })
}
