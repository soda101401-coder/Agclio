package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.runtimeFailureCode
import ai.antigem.data.agent.RuntimeFailureJournal
import ai.antigem.data.agent.RuntimeFailureStage
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal data class DshFailure(val message: String, val code: String?)

/** Single interpretation for the run phase, error card and foreground notification. */
internal fun JsonObject.dshFailure(): DshFailure? {
    val data = this["data"] as? JsonObject ?: this
    val reason = (data["reason"] ?: this["reason"]) as? JsonObject
    val status = (data.str("status") ?: str("status"))?.lowercase()
    val explicit = str("type") in setOf("turn/error", "session/error")
    val payload = listOf(reason?.get("error"), data["error"], data["failure"], this["error"], this["failure"])
        .firstOrNull { it != null && it !is JsonNull }
    if (!explicit && payload == null && reason?.str("kind") != "error" && status != "failed" && status != "error") {
        return null
    }
    val detail = payload as? JsonObject
    val message = listOf(
        detail?.str("message"), reason?.str("message"), reason?.str("error"), data.str("error"),
        data.str("failure"), str("error"), str("failure"), data.str("message"), data.str("reason"),
    ).firstOrNull { !it.isNullOrBlank() } ?: "本轮请求执行失败"
    return DshFailure(message, detail?.str("code") ?: data.str("code"))
}

internal fun RuntimeFailureJournal.recordDshFailure(
    session: String,
    message: String,
    source: String,
    sequence: Int? = null,
    code: String? = null,
    stage: RuntimeFailureStage = RuntimeFailureStage.RUN,
    submissionCheckpoint: Long? = null,
) {
    val save = dshSessionSaveFailed(message)
    val excerpt = message.take(4096)
    val reason = when {
        save -> "EXDEV"
        (code == "agent-preset/invalid" || excerpt.startsWith("[agent-preset/invalid]")) &&
            "tool-cordis (@deepseek-ai/dsh-tool-cordis)" in excerpt &&
            "waiting for cordisInspect" in excerpt -> "CORDIS_INSPECT"
        else -> runtimeFailureCode(excerpt, code)
    }
    report(session, if (save) RuntimeFailureStage.SAVE else stage, source, reason, sequence, submissionCheckpoint)
}
