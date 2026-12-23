package ai.antigem.ui.settings

/** Shortcuts can be nested (automation → extensions → native plugin).
 * Only actual shortcut sources are saved; ordinary pages retain their declared parent.
 */
internal fun settingsNavigationPath(
    current: SettingsSection,
    entryRoot: SettingsSection,
    shortcutSources: List<SettingsSection> = emptyList()
): List<SettingsSection> {
    var next = shortcutSources.lastIndex
    return generateSequence(current) { page ->
        val source = shortcutSources.getOrNull(next)
        when {
            page == entryRoot || page == SettingsSection.MAIN -> null
            source == null -> page.parent
            // Agents opens a hub first, unlike direct memory and plugin shortcuts.
            source == SettingsSection.AGENTS && page.parent != SettingsSection.MAIN -> page.parent
            else -> {
                next--
                source
            }
        }
    }.toList().asReversed()
}

fun providerLoginRouteFor(agent: ai.antigem.domain.model.AgentKind): SettingsSection = when (agent) {
    ai.antigem.domain.model.AgentKind.AGY -> SettingsSection.AGY_CLI
    ai.antigem.domain.model.AgentKind.CLAUDE -> SettingsSection.CLAUDE
    ai.antigem.domain.model.AgentKind.CODEX -> SettingsSection.CODEX
    ai.antigem.domain.model.AgentKind.OPENCODE -> SettingsSection.OPENCODE
    ai.antigem.domain.model.AgentKind.DSH -> SettingsSection.DSH
    else -> SettingsSection.AGENTS
}
