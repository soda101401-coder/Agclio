package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.runtimeFailureCode
import ai.antigem.data.agent.RuntimeFailureJournal
import ai.antigem.data.agent.RuntimeFailureStage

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
