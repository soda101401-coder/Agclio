package ai.antigem.data.local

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
        optString(name).takeIf { it.isNotBlank() }

    fun codex(value: JSONObject): List<NativeServiceEntry> {
        val rows = value.optJSONArray("instances") ?: return listOf(codexEntry(value))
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
                pendingTurns = pending.takeIf { phase == NativeServicePhase.LIVE }, exitCode = row.exitCode())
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

    fun paseo(value: JSONObject): List<NativeServiceEntry> {
        val rows = value.optJSONArray("instances") ?: return emptyList()
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val id = row.optString("runtimeId").takeIf { it.isNotBlank() }
                ?: row.optString("executionId").takeIf { it.isNotBlank() }
            val phase = when (row.optString("phase")) {
                "live" -> NativeServicePhase.LIVE
                "stopping" -> NativeServicePhase.STOPPING
                "reaped" -> NativeServicePhase.REAPED
                "failed" -> NativeServicePhase.FAILED
                else -> NativeServicePhase.UNKNOWN
            }
            NativeServiceEntry(RuntimeExecutionAgent.OTHER, phase, sessionId = id, runtimeId = row.runtimeId())
        }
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

    /** A successful native inventory is authoritative for its owner set.
     * Unknown operations with a concrete runtime may still be starting.
     * A failed/missing inventory for an agent is not evidence of absence. */
    fun recoveryRuntimeIds(entries: List<NativeServiceEntry>, agent: RuntimeExecutionAgent,
        previous: Set<String>): Set<String> {
        val rows = entries.filter { it.agent == agent }
        if (rows.isEmpty() || rows.any { it.phase == NativeServicePhase.UNKNOWN && it.runtimeId == null }) return previous
        return rows.mapNotNull { row ->
            row.runtimeId?.takeIf {
                row.phase in setOf(NativeServicePhase.LIVE, NativeServicePhase.STARTING, NativeServicePhase.UNKNOWN)
            }
        }.toSet()
    }

    fun aggregated(value: JSONObject): List<NativeServiceEntry> {
        val rows = mutableListOf<NativeServiceEntry>()
        rows += query(RuntimeExecutionAgent.CODEX) {
            codex(value.optJSONObject("codex") ?: JSONObject())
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
        value.optJSONObject("paseo")?.let { paseoJson ->
            rows += paseo(paseoJson)
        }
        value.optJSONObject("acp")?.let { rows += acp(it) }
        return rows
    }
}
