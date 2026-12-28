package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation

internal fun Conversation?.hasCodexMcpSessionSummary(): Boolean =
    this != null &&
        agent == AgentKind.CODEX &&
        acpProvider == null &&
        !isCloud &&
        !id.startsWith("codex-new-")
