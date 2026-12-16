package ai.antigem.protocol.acp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val agyForkStep = Regex("step-[0-9]{1,20}")

fun isAgyForkStepId(value: String): Boolean = agyForkStep.matches(value)

/** Native AGY 1.5.28+ fork point; plain forks still have no metadata. */
internal fun agyForkMetadata(messageId: String): JsonObject {
    require(isAgyForkStepId(messageId)) { "Antigravity requires a native step message ID" }
    return buildJsonObject {
        put("jetbrains", buildJsonObject {
            put("air", buildJsonObject {
                put("fork", buildJsonObject {
                    put("version", 1)
                    put("messageId", messageId)
                })
            })
        })
    }
}
