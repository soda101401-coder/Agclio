package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.acp.AcpDraftModelsPhase

internal enum class AcpModelPickerAction { NONE, LOAD_DRAFT, RECONNECT }

internal fun acpModelPickerAction(
    nativeSessionId: String,
    connection: AgentConnection?,
    draftPhase: AcpDraftModelsPhase?,
    canLoadDraft: Boolean,
): AcpModelPickerAction = when {
    connection == AgentConnection.CONNECTING -> AcpModelPickerAction.NONE
    connection == AgentConnection.READY && nativeSessionId.isNotBlank() -> AcpModelPickerAction.NONE
    nativeSessionId.isNotBlank() -> AcpModelPickerAction.RECONNECT
    canLoadDraft && draftPhase != AcpDraftModelsPhase.UNSUPPORTED -> AcpModelPickerAction.LOAD_DRAFT
    else -> AcpModelPickerAction.NONE
}
