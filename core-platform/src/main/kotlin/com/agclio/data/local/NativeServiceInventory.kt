package com.agclio.data.local

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Service/transport evidence only; a live service does not imply running Agent tools. */
enum class NativeServicePhase { UNSUPPORTED, UNBOUND, STARTING, LIVE, STOPPING, REAPED, FAILED, UNKNOWN }

data class NativeServiceEntry(
    val agent: RuntimeExecutionAgent,
    val phase: NativeServicePhase,
    val generation: Long? = null,
    val sessionId: String? = null,
    val pendingTurns: Int? = null,
    val exitCode: Int? = null,
    val runtimeId: String? = null
)

data class NativeServiceInventory(val hostGeneration: String?, val entries: List<NativeServiceEntry>)

internal object NativeServiceInventoryReader {
    fun query(agent: RuntimeExecutionAgent, read: () -> List<NativeServiceEntry>): List<NativeServiceEntry> {
        return try { read() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            listOf(NativeServiceEntry(agent, NativeServicePhase.UNKNOWN))
        }
    }

    private fun JSONObject.number(name: String): Long? = (opt(name) as? Number)?.toLong()
    private fun JSONObject.generation(): Long? = number("generation")
    private fun JSONObject.exitCode(): Int? = (opt("exitCode") as? Number)?.toInt()
    private fun JSONObject.runtimeId(name: String = "runtimeId"): String? =
        (opt(name) as? String)?.takeIf(String::isNotBlank)

    fun codex(value: JSONObject): List<NativeServiceEntry> {
        val rows = value.getJSONArray("instances")
        if (rows.length() == 0) return listOf(NativeServiceEntry(RuntimeExecutionAgent.CODEX, NativeServicePhase.UNBOUND))
        return List(rows.length()) { index -> codexEntry(rows.getJSONObject(index)) }
    }

    private fun codexEntry(value: JSONObject): NativeServiceEntry {
        val agent = RuntimeExecutionAgent.CODEX
        if (!value.optBoolean("bound")) return NativeServiceEntry(agent, if (value.has("bound")) NativeServicePhase.UNBOUND else NativeServicePhase.UNKNOWN)
        val running = value.optBoolean("running")
        val stopping = value.optBoolean("stopping")
        val reaped = value.optBoolean("reaped")
        val phase = when {
            reaped -> NativeServicePhase.REAPED
            stopping -> NativeServicePhase.STOPPING
            running -> NativeServicePhase.LIVE
            else -> NativeServicePhase.UNKNOWN
        }
        return NativeServiceEntry(agent, phase, value.generation(), runtimeId = value.runtimeId("instanceId"))
    }

    fun openCode(value: JSONObject): List<NativeServiceEntry> {
        val agent = RuntimeExecutionAgent.OPENCODE
        val rows = value.getJSONArray("instances")
        if (rows.length() == 0) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND))
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val id = row.optString("generation").takeIf { it.isNotBlank() }
            val phase = when (row.optString("phase")) {
                "live" -> NativeServicePhase.LIVE
                "stopping" -> NativeServicePhase.STOPPING
                "reaped" -> NativeServicePhase.REAPED
                "failed" -> NativeServicePhase.FAILED
                else -> NativeServicePhase.UNKNOWN
            }
            NativeServiceEntry(agent, phase, sessionId = id, runtimeId = row.runtimeId())
        }
    }

    private fun dsh(value: JSONObject): List<NativeServiceEntry> {
        val agent = RuntimeExecutionAgent.DSH
        check(value.getBoolean("success")) { "Rust DSH inventory unavailable" }
        val rows = value.getJSONArray("instances")
        if (rows.length() == 0) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND))
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val runtimeId = checkNotNull(row.runtimeId())
            val executionId = row.runtimeId("executionId")
            // An occupied native lock has no phase or execution ID. It is not stopped.
            val phase = if (executionId == null) NativeServicePhase.UNKNOWN else when (row.optString("phase")) {
                "live" -> NativeServicePhase.LIVE
                "stopping" -> NativeServicePhase.STOPPING
                "reaped" -> NativeServicePhase.REAPED
                "failed" -> NativeServicePhase.FAILED
                else -> NativeServicePhase.UNKNOWN
            }
            NativeServiceEntry(agent, phase, row.generation(), sessionId = executionId, runtimeId = runtimeId)
        }
    }

    fun claude(value: JSONObject): List<NativeServiceEntry> {
        val agent = RuntimeExecutionAgent.CLAUDE
        val entries = value.getJSONArray("sessions")
        if (entries.length() == 0) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND))
        return List(entries.length()) { index ->
            val row = entries.getJSONObject(index)
            val id = row.optString("id").takeIf { it.isNotBlank() }
            val live = row.optBoolean("live")
            val stopping = row.optBoolean("stopping")
            val reaped = row.optBoolean("reaped")
            val initialized = row.optBoolean("nativeInitialized")
            val phase = when {
                reaped -> NativeServicePhase.REAPED
                stopping -> NativeServicePhase.STOPPING
                live && initialized -> NativeServicePhase.LIVE
                live -> NativeServicePhase.STARTING
                else -> NativeServicePhase.UNKNOWN
            }
            val pending = row.number("pendingTurns")?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            NativeServiceEntry(agent, phase, row.generation(), id,
                pendingTurns = pending.takeIf { phase == NativeServicePhase.LIVE }, exitCode = row.exitCode(),
                runtimeId = row.runtimeId())
        }
    }

    fun hub(value: JSONObject): List<NativeServiceEntry> {
        val agent = RuntimeExecutionAgent.AGY
        if (!value.optBoolean("bound")) return listOf(NativeServiceEntry(agent, if (value.has("bound")) NativeServicePhase.UNBOUND else NativeServicePhase.UNKNOWN,
            runtimeId = value.runtimeId()))
        // Hub status reports startup and terminal phases. Only its existing
        // authenticated RPC observer can prove readiness; do not probe here.
        val phase = when (value.optString("phase")) {
            "starting" -> NativeServicePhase.STARTING
            "stopped", "exited" -> NativeServicePhase.REAPED
            "failed" -> NativeServicePhase.FAILED
            else -> NativeServicePhase.UNKNOWN
        }
        return listOf(NativeServiceEntry(agent, phase, value.generation(), exitCode = value.exitCode(), runtimeId = value.runtimeId()))
    }

    fun acp(value: JSONObject): List<NativeServiceEntry> {
        val rows = value.optJSONArray("instances") ?: return emptyList()
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val phase = when (row.optString("phase")) {
                "live" -> NativeServicePhase.LIVE
                "stopping" -> NativeServicePhase.STOPPING
                "failed" -> NativeServicePhase.FAILED
                else -> NativeServicePhase.UNKNOWN
            }
            NativeServiceEntry(RuntimeExecutionAgent.OTHER, phase,
                sessionId = row.optString("executionId").takeIf { it.isNotBlank() }, runtimeId = row.runtimeId())
        }
    }

    /** Project the Rust owner's explicit recovery set, not UI phase guesses. */
    fun recoveryRuntimeIds(value: JSONObject, agent: String): Set<String>? {
        val ids = value.optJSONArray(agent) ?: return null
        return (0 until ids.length()).mapTo(mutableSetOf()) { ids.getString(it) }
    }

    /** A busy native slot still belongs to its reported runtime; running=false does not retire it. */
    fun dshStopTargets(value: JSONObject): Map<String, String?> {
        val dsh = value.getJSONObject("dsh")
        check(dsh.getBoolean("success")) { "Rust DSH inventory unavailable" }
        val rows = dsh.getJSONArray("instances")
        return buildMap {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val runtimeId = row.getString("runtimeId")
                check(runtimeId.isNotBlank() && runtimeId !in this) { "Unconfirmed Rust DSH runtime" }
                val executionId = if (!row.has("phase")) {
                    check(row.isNull("executionId") && !row.getBoolean("running") && !row.getBoolean("reaped")) {
                        "Unconfirmed Rust DSH busy slot"
                    }
                    null
                } else row.getString("executionId").also {
                    check(it.isNotBlank()) { "Unconfirmed Rust DSH execution" }
                }
                put(runtimeId, executionId)
            }
        }
    }

    fun aggregated(value: JSONObject): List<NativeServiceEntry> {
        val rows = mutableListOf<NativeServiceEntry>()
        rows += query(RuntimeExecutionAgent.CODEX) {
            codex(value.getJSONObject("codex"))
        }
        value.optJSONObject("claude")?.let { claudeJson ->
            rows += query(RuntimeExecutionAgent.CLAUDE) {
                if (claudeJson.optBoolean("success", true)) claude(claudeJson)
                else listOf(NativeServiceEntry(RuntimeExecutionAgent.CLAUDE, NativeServicePhase.UNKNOWN))
            }
        }
        value.optJSONArray("agyHub")?.let { hubRows ->
            rows += query(RuntimeExecutionAgent.AGY) {
                List(hubRows.length()) { index -> hub(hubRows.getJSONObject(index)) }.flatten()
            }
        }
        value.optJSONObject("opencode")?.let { openCodeJson ->
            rows += query(RuntimeExecutionAgent.OPENCODE) {
                if (openCodeJson.optBoolean("success", true)) openCode(openCodeJson)
                else listOf(NativeServiceEntry(RuntimeExecutionAgent.OPENCODE, NativeServicePhase.UNKNOWN))
            }
        }
        rows += query(RuntimeExecutionAgent.DSH) {
            dsh(value.getJSONObject("dsh"))
        }
        value.optJSONObject("acp")?.let { rows += acp(it) }
        return rows
    }
}
