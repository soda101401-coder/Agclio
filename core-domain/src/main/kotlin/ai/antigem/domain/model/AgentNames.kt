package ai.antigem.domain.model

/**
 * Product names shown in the UI.
 *
 * Chat surfaces use [chat] (the name people say out loud), settings use [full]
 * (the product's complete name) so a settings header never reads like an
 * abbreviation the user has to decode.
 */
object AgentNames {

    /** Short name for chat surfaces: the top-bar capsule, composer, history rows. */
    fun chat(agent: AgentKind): String = when (agent) {
        AgentKind.AGY -> "Antigravity"
        AgentKind.DSH -> "DeepSeek"
        AgentKind.CLAUDE -> "Claude"
        AgentKind.CODEX -> "Codex"
        AgentKind.OPENCODE -> "OpenCode"
    }

    /** Full product name for settings pages and destructive/confirm copy. */
    fun full(agent: AgentKind): String = when (agent) {
        AgentKind.AGY -> "Antigravity"
        AgentKind.DSH -> "DeepSeek Harness"
        AgentKind.CLAUDE -> "Claude Code"
        AgentKind.CODEX -> "Codex"
        AgentKind.OPENCODE -> "OpenCode"
    }
}
