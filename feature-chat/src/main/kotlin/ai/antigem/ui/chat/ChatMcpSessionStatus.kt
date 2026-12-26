package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation

internal fun Conversation?.hasCodexMcpSessionSummary(): Boolean =
    this != null &&
        agent == AgentKind.CODEX &&
        acpProvider == null &&
        !isCloud &&
        !id.startsWith("codex-new-")
