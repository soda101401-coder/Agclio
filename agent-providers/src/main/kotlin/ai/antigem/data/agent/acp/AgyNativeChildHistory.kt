package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RustAcpHistory
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray

/** Observed, read-only native record. ALIVE is not proof of foreground activity. */
data class AgyNativeChild(
    val sessionId: String,
    val launchToolId: String,
    val launchTool: String,
    val role: String,
    val typeName: String,
    val prompt: String,
    val nativeState: String?,
)

data class AgyNativeChildSnapshot(
    val children: List<AgyNativeChild>,
    val unverifiedCount: Int,
    val history: List<JsonObject>? = null,
    val historyTruncated: Boolean = false,
    val skippedHistoryRecords: Int = 0,
)

internal object AgyNativeChildHistory {
    suspend fun inspect(context: Context, runtime: RuntimeEnvironment, root: String, selected: String?): AgyNativeChildSnapshot {
        val response = RustAcpHistory.read(context, runtime, root, selected = selected)
        val rows = response.getJSONArray("children")
        val children = List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            AgyNativeChild(
                sessionId = row.getString("sessionId"),
                launchToolId = row.getString("launchToolId"),
                launchTool = row.getString("launchTool"),
                role = row.getString("role"),
                typeName = row.getString("typeName"),
                prompt = row.getString("prompt"),
                nativeState = if (row.isNull("nativeState")) null else row.getString("nativeState"),
            )
        }
        return AgyNativeChildSnapshot(children, response.getInt("unverifiedCount"),
            response.optJSONArray("history")?.objects(), response.getBoolean("truncated"), response.getInt("skipped"))
    }

    suspend fun inspectTasks(context: Context, runtime: RuntimeEnvironment, root: String): AgyNativeTaskSnapshot {
        val response = RustAcpHistory.read(context, runtime, root, tasks = true)
        val records = response.optJSONArray("history")?.objects().orEmpty()
        return AgyNativeTaskSnapshot(projectAgyNativeTasks(root, records),
            response.getBoolean("truncated") || response.getInt("skipped") > 0, System.currentTimeMillis())
    }

    private fun JSONArray.objects(): List<JsonObject> =
        List(length()) { index -> Json.parseToJsonElement(getJSONObject(index).toString()) as JsonObject }
}
