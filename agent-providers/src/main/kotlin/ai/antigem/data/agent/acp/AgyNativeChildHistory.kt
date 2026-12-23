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

