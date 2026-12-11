package ai.antigem.data.agent.native

import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.domain.model.AgentKind

/**
 * Which engines can hold their own instruction files.
 *
 * A capable engine is edited through its native file and needs no App-side copy; an
 * engine without native instructions is covered by the App global context instead.
 * This table is the single place that answers "does this agent own instructions?".
 */
object NativeInstructions {

    enum class Scope { GLOBAL, PROJECT }

    data class Source(
        val label: String,
        val pathHint: String,
        val kind: AgyNativeConfigKind,
        val scope: Scope,
    )

    private val table: Map<AgentKind, List<Source>> = mapOf(
        AgentKind.AGY to listOf(
            Source("~/.gemini/AGENTS.md", "AGY 全局指令", AgyNativeConfigKind.AGENTS_MD, Scope.GLOBAL),
            Source("~/.gemini/GEMINI.md", "AGY 全局规则", AgyNativeConfigKind.GEMINI_MD, Scope.GLOBAL),
            Source("AGENTS.md", "工作区共享指令", AgyNativeConfigKind.AGENTS_MD, Scope.PROJECT),
            Source("GEMINI.md", "工作区 AGY 指令", AgyNativeConfigKind.GEMINI_MD, Scope.PROJECT),
        ),
        AgentKind.CLAUDE to listOf(
            Source("~/.claude/CLAUDE.md", "Claude 全局指令", AgyNativeConfigKind.CLAUDE_USER_MD, Scope.GLOBAL),
            Source("~/.claude/rules/agclio-global-context.md", "Claude 全局规则", AgyNativeConfigKind.CLAUDE_USER_RULES, Scope.GLOBAL),
            Source("CLAUDE.md", "工作区 Claude 指令", AgyNativeConfigKind.CLAUDE_PROJECT_MD, Scope.PROJECT),
        ),
        AgentKind.CODEX to listOf(
            Source("~/.codex/AGENTS.md", "Codex 全局指令", AgyNativeConfigKind.CODEX_USER_AGENTS, Scope.GLOBAL),
            Source("~/.codex/AGENTS.override.md", "Codex 全局覆盖", AgyNativeConfigKind.CODEX_USER_OVERRIDE, Scope.GLOBAL),
            Source("AGENTS.md", "工作区共享指令", AgyNativeConfigKind.AGENTS_MD, Scope.PROJECT),
        ),
        AgentKind.OPENCODE to listOf(
            Source("~/.config/opencode/AGENTS.md", "OpenCode 全局指令", AgyNativeConfigKind.OPENCODE_USER_AGENTS, Scope.GLOBAL),
            Source("AGENTS.md", "工作区共享指令", AgyNativeConfigKind.AGENTS_MD, Scope.PROJECT),
        ),
        AgentKind.DSH to listOf(
            Source("~/.dsh/AGENTS.md", "DSH 全局指令", AgyNativeConfigKind.DSH_HOME_AGENTS, Scope.GLOBAL),
            Source("~/.agents/AGENTS.md", "共享 Agent 全局指令", AgyNativeConfigKind.DSH_SHARED_AGENTS, Scope.GLOBAL),
            Source("AGENTS.md", "工作区共享指令", AgyNativeConfigKind.AGENTS_MD, Scope.PROJECT),
        ),
    )

    fun sources(agent: AgentKind): List<Source> = table[agent].orEmpty()

    fun supports(agent: AgentKind): Boolean = table[agent].orEmpty().isNotEmpty()
}
