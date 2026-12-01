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
    val exitCode: Int? = null
)

data class NativeServiceInventory(val hostGeneration: String?, val entries: List<NativeServiceEntry>)

internal object NativeServiceInventoryReader {
    fun query(agent: RuntimeExecutionAgent, supported: Boolean, read: () -> List<NativeServiceEntry>): List<NativeServiceEntry> {
        if (!supported) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNSUPPORTED))
        return try { read() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            listOf(NativeServiceEntry(agent, NativeServicePhase.UNKNOWN))
        }
    }

    private fun JSONObject.flag(name: String): Boolean = opt(name) as? Boolean ?: error("Missing flag")
    private fun JSONObject.number(name: String): Long? =
        (opt(name) as? Number)?.let { n -> n.toLong().takeIf { n.toDouble() == it.toDouble() } }
    private fun JSONObject.generation(): Long = number("generation")?.takeIf { it > 0 } ?: error("Missing generation")
    private fun JSONObject.exitCode(): Int? = number("exitCode")?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()

    fun codex(value: JSONObject): List<NativeServiceEntry> {
        val rows = value.optJSONArray("instances") ?: return listOf(codexEntry(value))
        require(rows.length() <= 32)
        if (rows.length() == 0) return listOf(NativeServiceEntry(RuntimeExecutionAgent.CODEX, NativeServicePhase.UNBOUND))
        return List(rows.length()) { index -> codexEntry(rows.getJSONObject(index)) }
    }

    private fun codexEntry(value: JSONObject): NativeServiceEntry {
        val agent = RuntimeExecutionAgent.CODEX
        if (!value.flag("bound")) return NativeServiceEntry(agent, NativeServicePhase.UNBOUND)
        val running = value.flag("running")
        val stopping = value.flag("stopping")
        val reaped = value.flag("reaped")
        val phase = when {
            reaped -> NativeServicePhase.REAPED
            stopping -> NativeServicePhase.STOPPING
            running -> NativeServicePhase.LIVE
            else -> NativeServicePhase.UNKNOWN
        }
        return NativeServiceEntry(agent, phase, value.generation())
    }

    fun openCode(value: JSONObject): List<NativeServiceEntry> {
        val agent = RuntimeExecutionAgent.OPENCODE
        val rows = value.getJSONArray("instances")
        require(rows.length() <= 32)
        if (rows.length() == 0) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND))
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val id = row.getString("generation")
            require(java.util.UUID.fromString(id).toString() == id)
            val phase = if (row.flag("running")) NativeServicePhase.LIVE else NativeServicePhase.UNKNOWN
            NativeServiceEntry(agent, phase, sessionId = id)
        }
    }

    fun claude(value: JSONObject): List<NativeServiceEntry> {
        val agent = RuntimeExecutionAgent.CLAUDE
        val entries = value.getJSONArray("sessions")
        require(entries.length() <= 8)
        if (entries.length() == 0) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND))
        val seen = mutableSetOf<String>()
        return List(entries.length()) { index ->
            val row = entries.getJSONObject(index)
            val id = row.getString("id")
            require(id.length == 36 && runCatching { java.util.UUID.fromString(id) }.isSuccess && seen.add(id))
            val live = row.flag("live")
            val stopping = row.flag("stopping")
            val reaped = row.flag("reaped")
            val initialized = row.flag("nativeInitialized")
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
        if (!value.flag("bound")) return listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND))
        // Hub status reports startup and terminal phases. Only its existing
        // authenticated RPC observer can prove readiness; do not probe here.
        val phase = when (value.optString("phase")) {
            "starting" -> NativeServicePhase.STARTING
            "stopped", "exited" -> NativeServicePhase.REAPED
            "failed" -> NativeServicePhase.FAILED
            else -> NativeServicePhase.UNKNOWN
        }
        return listOf(NativeServiceEntry(agent, phase, value.generation(), exitCode = value.exitCode()))
    }
}
