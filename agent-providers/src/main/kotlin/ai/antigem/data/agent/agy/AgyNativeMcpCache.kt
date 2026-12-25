package ai.antigem.data.agent.agy

import android.content.Context
import ai.antigem.data.session.SessionRuntimeJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable
data class AgyCachedMcpTool(val name: String, val description: String?, val parameters: JsonElement?)

@Serializable
data class AgyCachedMcpDefinitions(
    val path: String,
    val instructions: String?,
    val tools: List<AgyCachedMcpTool>,
    val invalidCount: Int,
)

/** Historical native discovery evidence, never an assertion that the server is connected. */
class AgyNativeMcpCache(context: Context) {
    private val manager = AgyNativeConfigManager(context)

    suspend fun read(expected: AgyNativeConfigSnapshot, server: String): AgyCachedMcpDefinitions =
        SessionRuntimeJson.decodeFromJsonElement(manager.readMcpCache(expected, server))
}
