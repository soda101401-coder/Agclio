package ai.antigem.ui.settings

import ai.antigem.domain.model.AgentKind

/** Manual plugin sources are only implemented by these two existing native adapters. */
internal fun canAddNativePluginSource(claudeAvailable: Boolean, codexAvailable: Boolean, enabledAgents: Set<AgentKind>): Boolean =
    (claudeAvailable && AgentKind.CLAUDE in enabledAgents) ||
        (codexAvailable && AgentKind.CODEX in enabledAgents)
