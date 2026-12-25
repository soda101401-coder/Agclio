package ai.antigem.ui.settings

import ai.antigem.domain.model.AgentKind

/** Retain the old saved IDs but put installed inventories first in the visible selector. */
internal enum class ExtensionPage(val savedId: Int) {
    MCP(1), SKILLS(2), DISCOVER(0);

    companion object {
        fun fromSavedId(savedId: Int): ExtensionPage = entries.firstOrNull { it.savedId == savedId } ?: MCP
    }
}

/** Manual plugin sources are only implemented by these two existing native adapters. */
internal fun canAddNativePluginSource(claudeAvailable: Boolean, codexAvailable: Boolean, enabledAgents: Set<AgentKind>): Boolean =
    (claudeAvailable && AgentKind.CLAUDE in enabledAgents) ||
        (codexAvailable && AgentKind.CODEX in enabledAgents)
