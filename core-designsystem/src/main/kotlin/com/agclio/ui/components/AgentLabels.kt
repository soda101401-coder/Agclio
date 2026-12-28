package com.agclio.ui.components

import com.agclio.domain.model.AgentKind

fun AgentKind.label(): String = when (this) {
    AgentKind.AGY -> "Antigravity"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.CODEX -> "Codex"
    AgentKind.DSH -> "DeepSeek DSH"
}
